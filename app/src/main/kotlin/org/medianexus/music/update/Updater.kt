package org.medianexus.music.update

import android.content.Intent
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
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
    private val reconcileScope: CoroutineScope = scope,
    private val display: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Main,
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
        fun commit(file: File, sha256: String, opened: (Int) -> Unit, committed: (Int) -> Unit, lastLook: (Slow) -> String?): Committed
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
    data class Quick(
        val sounding: Boolean, val downloading: Boolean, val writing: Boolean, val onScreen: Boolean,
        val car: Boolean = false, val peerPaused: Boolean = false,
    )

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
        val startingPlayback: Boolean = false,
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
        val sessionHold: Moment.Why? = null,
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
    @Volatile var beta: Boolean = when (store.kept.channel) {
        "beta" -> true
        "stable" -> false
        else -> app.builtAsBeta
    }
        private set

    private val shown = MutableStateFlow(View(beta, app.installed, Status.Idle(store.kept.upToDateAt)))
    val view: StateFlow<View> = shown.asStateFlow()

    private val installerWait = MutableStateFlow(false)
    val installerUnanswered: StateFlow<Boolean> = installerWait.asStateFlow()

    private val asking = MutableStateFlow<Question?>(null)
    val questions: StateFlow<Question?> = asking.asStateFlow()

    /** The offer the core made and the APK the chosen release lists. */
    private class Current(val offer: Offer, val asset: Asset) {
        val digest: String? get() = asset.digest?.removePrefix("sha256:")?.lowercase()
        val refusalKey: String by lazy {
            // Store an identity rather than the URL. A refreshed asset may correct its size
            // or address without changing its version or digest.
            val fields = listOf(asset.name, asset.url, asset.size.toString(), digest.orEmpty())
            MessageDigest.getInstance("SHA-256").digest(fields.joinToString("") { "${it.length}:$it" }.encodeToByteArray())
                .joinToString("") { "%02x".format(it) }
        }
    }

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
    /** A previous process's record. A success in this process leaves its own record for the
     *  replacement to consume, even if the old process sees the Android result first. */
    private val installingAtStart = store.kept.installing
    /** Android Auto as last asked (for the hand-over to Android's confirmation, which may not
     *  wait on the provider). */
    @Volatile private var lastCar: Car = Car.UNKNOWN
    private var reconcileTimer: Job? = null
    private var reconciling = false
    private var reconcileAgain = false
    private var reconcileDelay = BUSY_RECHECK_MS
    private var sessionHold: Moment.Why? = null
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
        shown.value = View(beta, app.installed, status, trouble, heldBy, sessionHold)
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
                store.change { it.copy(installing = null) }
            }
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
        reconcile()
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

    /** The app's screens came to the front. Android may have lost an installer result. */
    fun inFront() = on {
        reconcile()
        if (checkFailed || clock() - store.kept.lastCheckAt >= RECHECK_MS) check(manual = false)
        else if (downloadFailures > 0 && download == null && store.kept.ready == null) fetch(force = false)
    }

    /** "Check for updates". */
    fun checkNow() = on { reconcile(); check(manual = true) }

    /** "Update channel": Stable takes back a beta on offer at once (even one downloading,
     *  downloaded, being installed or waiting for Android's confirmation); either drops checks
     *  already under way, and a check goes out at once. The change is made under the gate: the
     *  last look before a commit sees it, or the commit came first. */
    fun choose(beta: Boolean) = on {
        val withdrawn = gate.locked {
            this.beta = beta
            offers.channelChanged(beta).also { if (it) authoriseLocked(null) }
        }
        store.change { it.copy(channel = if (beta) "beta" else "stable") }
        note("Update: channel ${if (beta) "Beta" else "Stable"}")
        if (withdrawn) {
            note("Update: the beta on offer was taken back")
            withdrawFiles(null)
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
        val mine = attempt
        if (mine != null && sessionHold != null) {
            end(mine, "Update: trying session ${mine.session} again at the owner's request")
        }
        reconcile()
        decide()
    }

    internal fun peerPauseChanged() = on {
        val mine = attempt
        if (mine?.state == Attempt.State.AWAITING_CONFIRMATION && mine.confirmShown && app.quick().peerPaused) {
            end(mine, "Update: a peer pause began while Android's confirmation was up; session ${mine.session} abandoned")
        } else decide()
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
            if (mine.confirmShown && (now.sounding || now.car || now.startingPlayback)) {
                end(mine, "Update: ${when { now.sounding -> "music started"; now.startingPlayback -> "a Play arrived"; else -> "Android Auto connected" }} while Android's confirmation was up; session ${mine.session} abandoned")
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

    /** The Activity acknowledges the handoff only once Android accepted the launch. */
    fun launchConfirmation(session: Int, resumedAndUnlocked: () -> Boolean, launch: (Intent) -> Unit): Boolean {
        val mine = attempt ?: return false
        if (mine.session != session || mine.state != Attempt.State.AWAITING_CONFIRMATION || mine.confirmShown) return false
        val intent = mine.confirm ?: return false
        val why = gate.locked { handOver(mine) }
        val launched = why == null && runCatching {
            if (resumedAndUnlocked()) {
                launch(intent)
                true
            } else false
        }.getOrDefault(false)
        if (launched) gate.locked {
            if (attempt === mine && mine.state == Attempt.State.AWAITING_CONFIRMATION) mine.confirmShown = true
        }
        on {
            if ((asking.value as? Question.Confirm)?.session == session) asking.value = null
            if (attempt !== mine || mine.state != Attempt.State.AWAITING_CONFIRMATION) return@on
            if (!launched) {
                note("Update: Android's confirmation not shown: ${why ?: "the Activity was not ready or Android refused the launch"}")
                later(BUSY_RECHECK_MS)
            } else {
                note("Update: showing Android's confirmation (session $session)")
                store.change { kept -> kept.copy(installing = kept.installing?.let { if (it.session == session) it.copy(byHand = true) else it }) }
                val latest = around
                if (app.quick().sounding || latest?.car == true || latest?.startingPlayback == true) {
                    end(mine, "Update: Android's confirmation was overtaken by Play or Android Auto")
                }
            }
        }
        return launched
    }

    /** Why Android's confirmation may not be shown now, from what is held in memory. */
    private fun handOver(mine: Attempt): String? {
        if (attempt !== mine || mine.state != Attempt.State.AWAITING_CONFIRMATION) return "the attempt ended"
        val now = current ?: return "no longer offered"
        if (now.offer != mine.offer || !mine.authorises(now.asset.digest, now.asset.size)) return "a different file is now offered for ${mine.version}"
        if (!offers.allowed(mine.offer, beta)) return "no longer allowed on ${channel(beta)}"
        val quick = app.quick()
        return when {
            quick.sounding -> "music is playing or about to"
            lastCar == Car.CONNECTED || quick.car || around?.car == true -> "Android Auto is connected"
            quick.downloading -> "a song is downloading"
            quick.writing -> "a write is under way"
            !quick.onScreen -> "the app is not on screen"
            else -> null
        }
    }

    /** Android's answer belongs to the live attempt or to the matching record from a prior process. */
    fun installAnswered(session: Int, status: Int, confirm: Intent?) = on {
        val mine = attempt
        if (mine == null || mine.session != session) {
            note("Update: Android's answer for session $session is not the attempt's${mine?.let { " ($it)" } ?: ""}; nothing done")
            if (store.kept.installing?.session == session || status == STATUS_PENDING_USER_ACTION) reconcile()
            return@on
        }
        if (status == STATUS_SUCCESS) {
            end(mine, "Update: Android installed it", Attempt.End.Installed, gone = true)
            return@on
        }
        if (mine.state == Attempt.State.ENDING) {
            if (status != STATUS_PENDING_USER_ACTION) end(mine, "", gone = true)
            return@on
        }
        when {
            status == STATUS_PENDING_USER_ACTION && confirm != null -> {
                gate.locked {
                    mine.confirm = confirm
                    mine.confirmShown = false
                    mine.state = Attempt.State.AWAITING_CONFIRMATION
                }
                note("Update: Android asks for a tap to install (session $session); shown only on the app's screen, unlocked")
                set(Status.Ready(mine.offer.version, mine.offer.beta, Moment.Why.NEEDS_CONFIRMING), heldBy = null)
                scheduleReconcile()
                decide()
            }
            status == STATUS_PENDING_USER_ACTION -> end(mine, "Update: Android asks for a tap but gave no screen for it", Attempt.End.Failed())
            else -> end(mine, "Update: the install ${if (status == STATUS_FAILURE_ABORTED) "was declined" else "failed (Android's status $status)"} (session $session); not tried again by itself until the app's next start or Update now", Attempt.End.Failed(status), gone = true)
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
        if (attempt?.state.let { it == Attempt.State.VERIFYING || it == Attempt.State.COPYING || it == Attempt.State.COMMITTED }) return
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
                val (answered, previous) = gate.locked {
                    val was = current
                    val answerForOffer = offers.answered(ticket, found)
                    when (answerForOffer) {
                        Answered.Latest -> authoriseLocked(null)
                        is Answered.Offered -> {
                            val next = Current(answerForOffer.offer, checkNotNull(asset))
                            if (was == null || was.offer != next.offer || was.asset != next.asset) authoriseLocked(next)
                        }
                        Answered.Stale -> Unit
                    }
                    answerForOffer to was
                }
                when (answered) {
                    Answered.Stale -> if (shown.value.status is Status.Checking) set(restore(before)) else Unit
                    Answered.Latest -> {
                        store.change { it.copy(lastCheckAt = clock(), upToDateAt = clock()) }
                        note("Update: checked ${channel(beta)}: up to date (${app.installed})")
                        withdrawFiles(null)
                        set(Status.Idle(store.kept.upToDateAt), trouble = null)
                    }
                    is Answered.Offered -> {
                        store.change { it.copy(lastCheckAt = clock()) }
                        val next = checkNotNull(current)
                        if (answered.new) note("Update: checked ${channel(beta)}: ${if (next.offer.beta) "beta " else ""}${next.offer.version} found")
                        if (next !== previous) {
                            if (previous?.offer == next.offer) note("Update: ${next.offer.version} is now another file; the one kept is dropped")
                            withdrawFiles(next)
                        }
                        if (shown.value.trouble is Trouble.Check) set(shown.value.status, trouble = null)
                        val mine = attempt
                        if (mine?.state == Attempt.State.AWAITING_CONFIRMATION) {
                            set(Status.Ready(mine.offer.version, mine.offer.beta, Moment.Why.NEEDS_CONFIRMING))
                        } else if (download == null) {
                            fetch(force = false)
                        } else {
                            set(shown.value.status)
                        }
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
        if (!sizeOk) note("Update: a release was passed over: its APK is larger than any build")
        codeOk && sizeOk
    }

    /** Publish the new authorisation and invalidate the old attempt in one gate turn. */
    private fun authoriseLocked(next: Current?) {
        current = next
        val mine = attempt ?: return
        if (next == null || mine.offer != next.offer || !mine.authorises(next.asset.digest, next.asset.size)) {
            if (mine.ending == null) mine.ending = Attempt.End.Retry()
            mine.state = Attempt.State.ENDING
        }
    }

    private fun withdrawFiles(next: Current?) {
        download?.cancel()
        downloadRetry?.cancel()
        downloadFailures = 0
        val ready = store.kept.ready
        if (ready != null && (next == null || ready.version != next.offer.version.toString() ||
                ready.sha256 != next.digest || ready.size != next.asset.size)) dropReady()
        asked = false
        attempt?.takeIf { it.state == Attempt.State.ENDING }?.let {
            end(it, "Update: the attempt for ${it.version} ended: it is no longer the file offered")
        }
    }

    private fun dropReady() {
        store.kept.ready?.let { File(folder, it.file).delete() }
        store.change { it.copy(ready = null) }
    }

    // ---- downloading ------------------------------------------------------------------------

    private fun fetch(force: Boolean) {
        val now = current ?: return
        if (download != null || attempt != null) return
        val ready = store.kept.ready
        val kept = ready?.takeIf {
            it.version == now.offer.version.toString() && it.sha256 == now.digest &&
                it.size == now.asset.size && File(folder, it.file).isFile
        }
        val network = around ?: Around(unmetered = false)
        val refusedBefore = store.kept.refused == UpdateStore.Refused(now.offer.version.toString(), now.refusalKey)
        if (kept == null) {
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
        }
        val started = offers.startDownload(beta) ?: return
        val job = on {
            if (kept == null) {
                downloadFile(now, started, network)
            } else {
                val file = File(folder, kept.file)
                val refusal = withContext(io) { verify(file, now, started) }
                if (current !== now) return@on
                if (refusal == null) finished(started, file)
                else {
                    dropReady()
                    refused(now, refusal)
                }
            }
        }
        download = job
        job.invokeOnCompletion {
            on {
                if (offers.busy()) offers.downloadDone(started, beta)
                download = null
                if (current !== now) fetch(force = false)
            }
        }
    }

    private suspend fun downloadFile(now: Current, started: Offer, network: Around) {
        val asset = now.asset
        if (asset.size > MAX_APK_BYTES) return refused(now, Verdict.Refusal.TOO_LARGE)
        val space = withContext(io) { folder.mkdirs(); app.spaceFor(folder) }
        if (current !== now) return
        if (space < asset.size + SPACE_MARGIN) {
            note("Update: no space to download ${started.version} (${asset.size / 1_000_000} MB)")
            set(Status.Found(started.version, started.beta, Waiting.NOTHING), Trouble.Download(Failure.NO_SPACE, 0))
            return
        }
        note("Update: downloading ${started.version}${if (!network.unmetered) " (on mobile data, asked)" else ""}")
        set(Status.Downloading(started.version, started.beta, 0), trouble = null)
        val part = File(folder, "NexusMusic-Android-${started.version}.apk.part")
        var lastPercent = -1
        try {
            val got = withContext(io) {
                folder.listFiles()?.filter { (it.name.endsWith(".apk.part") || it.name.endsWith(".apk.part.meta")) && !it.name.startsWith(part.name) }?.forEach { it.delete() }
                source.download(asset, part) { bytes ->
                    val percent = if (asset.size > 0) (bytes * 100 / asset.size).toInt() else 0
                    if (percent != lastPercent) {
                        lastPercent = percent
                        on { if (shown.value.status is Status.Downloading && current === now) set(Status.Downloading(started.version, started.beta, percent)) }
                    }
                }
            }
            if (current !== now) {
                dropPart(part)
                return
            }
            when (got) {
                is Fetched.Failed -> downloadFailed(now, part, got)
                is Fetched.Ok -> {
                    val refusal = withContext(io) { verify(part, now, started, sha256 = got.value) }
                    if (current !== now || refusal != null) {
                        dropPart(part)
                        if (current === now && refusal != null) refused(now, refusal)
                        return
                    }
                    val file = File(folder, "NexusMusic-Android-${started.version}.apk")
                    file.delete()
                    File(part.path + ".meta").delete()
                    if (!part.renameTo(file)) {
                        dropPart(part)
                        note("Update: the download of ${started.version} couldn't be kept")
                        set(Status.Found(started.version, started.beta, Waiting.NOTHING), Trouble.Download(Failure.WRITE, 0))
                        return
                    }
                    downloadFailures = 0
                    store.change { it.copy(ready = UpdateStore.Ready(started.version.toString(), got.value, asset.size, file.name), refused = null) }
                    note("Update: ${started.version} downloaded and verified")
                    finished(started, file)
                }
            }
        } catch (stopped: kotlinx.coroutines.CancellationException) {
            dropPart(part)
            throw stopped
        }
    }

    private fun downloadFailed(now: Current, part: File, got: Fetched.Failed) {
        val started = now.offer
        if (got.refusal != null || got.why !in RESUMABLE) dropPart(part)
        if (got.refusal != null) return refused(now, got.refusal)
        note("Update: the download of ${started.version} failed (${got.why.noted}${if (got.status != 0) " ${got.status}" else ""}${if (got.detail.isNotEmpty()) ", ${got.detail}" else ""})")
        downloadFailures++
        if (got.why != Failure.NO_SPACE && downloadFailures <= RETRIES_MS.size) {
            val wait = RETRIES_MS[downloadFailures - 1]
            downloadRetry?.cancel()
            downloadRetry = scope.launch(confined) {
                delay(wait)
                if (current === now && download == null && store.kept.ready == null) fetch(force = false)
            }
        }
        set(Status.Found(started.version, started.beta, if (around?.connected != false) Waiting.NOTHING else Waiting.NETWORK), Trouble.Download(got.why, got.status))
    }

    private fun dropPart(part: File) {
        part.delete()
        File(part.path + ".meta").delete()
    }

    /** A verified file for `started`: still the offer, on this channel? Then it is ready. */
    private fun finished(started: Offer, file: File) {
        when (val done = offers.downloadDone(started, beta)) {
            Downloaded.Install -> {
                set(Status.Ready(started.version, started.beta, sessionHold), trouble = null)
                on { decide() }
            }
            is Downloaded.Superseded -> {
                file.delete()
                if (store.kept.ready?.file == file.name) store.change { it.copy(ready = null) }
                note("Update: ${started.version} was no longer the offer; its file was deleted")
                if (done.heldBusy && current == null) set(Status.Idle(store.kept.upToDateAt))
            }
        }
    }

    private fun refused(fetched: Current, refusal: Verdict.Refusal) {
        note("Update: ${fetched.offer.version} refused: ${refusal.noted}; the file was deleted")
        if (current !== fetched) return
        store.change { it.copy(refused = UpdateStore.Refused(fetched.offer.version.toString(), fetched.refusalKey)) }
        set(Status.Found(fetched.offer.version, fetched.offer.beta, Waiting.REFUSED_BEFORE), Trouble.Refused(refusal))
    }

    /** [Verdict] on `file`, downloaded for `offer`. `sha256` when the download measured it. */
    private fun verify(file: File, now: Current, offer: Offer, sha256: String? = null): Verdict.Refusal? {
        val code = rules.versionCode(offer.version) ?: return Verdict.Refusal.NOT_THE_OFFER
        val digest = sha256 ?: try {
            hash(file)
        } catch (_: java.io.IOException) {
            return Verdict.Refusal.SIZE
        }
        val read = app.read(file)
        val facts = Verdict.Facts(
            statedSize = now.asset.size,
            statedSha256 = now.asset.digest?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"),
            size = file.length(),
            sha256 = digest,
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
        if (mine == null && sessionHold != null) return
        // (Android Auto asked now, with its deadline, off this thread: M2.)
        val slow = withContext(io) { app.slow() }
        if (attempt !== mine || (mine != null && mine.state != Attempt.State.AWAITING_CONFIRMATION)) return
        lastCar = slow.car
        val quick = app.quick()
        val awaiting = mine != null
        val now = Moment.Now(
            ready = ready || awaiting,
            sounding = around.sounding || quick.sounding,
            peerPaused = gate.peerPausePending() || quick.peerPaused,
            car = quick.car || this.around?.car == true || slow.car == Car.CONNECTED,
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
                val reason = when {
                    awaiting && decision.why !in setOf(Moment.Why.SOUNDING, Moment.Why.PEER_PAUSE, Moment.Why.IN_CAR) -> Moment.Why.NEEDS_CONFIRMING
                    (decision.why == Moment.Why.CAR_UNKNOWN || decision.why == Moment.Why.ON_SCREEN) &&
                        displayedCarHold() != null -> Moment.Why.IN_CAR
                    else -> decision.why
                }
                set(Status.Ready(shownVersion.version, shownVersion.beta, reason), heldBy = held)
                // Asked again when what holds it back may have gone, while the app runs. What
                // the app is told of by itself (the music as the player reports it, the car's
                // broadcast, the screens) asks again when it changes; the rest is looked at
                // again on a timer: the quiet after the music, a download or a write, a Play
                // on its way, a car that could not be asked or whose broadcast has not come.
                val again = when (decision.why) {
                    Moment.Why.JUST_STOPPED -> (Moment.QUIET_MS - (now.quietForMs ?: 0)).coerceAtLeast(1_000)
                    Moment.Why.DOWNLOADING, Moment.Why.WRITING, Moment.Why.CAR_UNKNOWN -> BUSY_RECHECK_MS
                    Moment.Why.SOUNDING -> if (around.sounding) null else BUSY_RECHECK_MS
                    Moment.Why.PEER_PAUSE -> if (quick.peerPaused) null else BUSY_RECHECK_MS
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

    /** End once, retaining the attempt while a worker or an Android session can still own it. */
    private fun end(mine: Attempt, why: String, result: Attempt.End = Attempt.End.Retry(), gone: Boolean = false) {
        val ended = gate.locked {
            if (attempt !== mine) return@locked false
            if (mine.ending == null || result == Attempt.End.Installed) mine.ending = result
            mine.state = Attempt.State.ENDING
            if (gone) mine.sessionGone = true
            if (mine.workerActive || (mine.session >= 0 && !mine.sessionGone)) return@locked false
            mine.state = Attempt.State.ENDED
            attempt = null
            if (mine.ending == Attempt.End.Installed) current = null
            true
        }
        if (attempt !== mine && !ended) return
        if (why.isNotEmpty()) noteNow(why)
        if (!ended) {
            if (mine.session >= 0 && !mine.sessionGone) {
                holdSessions(Moment.Why.SESSION_HELD)
                if (!mine.workerActive && !reconciling) on { reconcile() }
                else scheduleReconcile()
            } else {
                scheduleReconcile()
            }
            return
        }
        confirmAgain?.cancel()
        if ((asking.value as? Question.Confirm)?.session == mine.session) asking.value = null
        // A final Android result is new evidence. Refresh the list promptly instead of
        // carrying an expired hold in About until the next scheduled poll.
        if (gone && sessionHold != null) on { reconcile() }
        val outcome = mine.ending
        if (outcome == Attempt.End.Installed) {
            dropReady()
            set(Status.Idle(store.kept.upToDateAt), trouble = null, heldBy = null)
            return
        }
        store.change { it.copy(installing = it.installing?.takeUnless { was -> was.session == mine.session }) }
        val now = current
        when (outcome) {
            is Attempt.End.Failed -> {
                blocked = true
                if (now?.offer == mine.offer) set(Status.Ready(mine.offer.version, mine.offer.beta, Moment.Why.DECLINED), Trouble.Install(outcome.status))
            }
            is Attempt.End.Retry -> again(outcome.reason)
            else -> Unit
        }
    }

    // A final-look veto remains visible across a Ready refresh while the controller is here.
    private fun displayedCarHold(): Moment.Why? =
        (shown.value.status as? Status.Ready)?.why?.takeIf { it == Moment.Why.IN_CAR && CarControllers.isConnected }

    private fun again(reason: Moment.Why? = displayedCarHold()) {
        val now = current ?: return
        if (attempt != null) return
        val ready = store.kept.ready
        if (ready == null || ready.sha256 != now.digest || ready.size != now.asset.size) {
            fetch(force = false)
            return
        }
        set(Status.Ready(now.offer.version, now.offer.beta, sessionHold ?: reason), heldBy = null)
        if (sessionHold == null) later(if (asked) 0 else BUSY_RECHECK_MS)
    }

    private fun holdSessions(reason: Moment.Why?) {
        if (reason == sessionHold) return
        val old = sessionHold
        sessionHold = reason
        val status = shown.value.status
        if (status is Status.Ready && (reason != null || status.why == old)) {
            val waitingForTap = attempt?.state == Attempt.State.AWAITING_CONFIRMATION
            set(status.copy(why = reason ?: Moment.Why.NEEDS_CONFIRMING.takeIf { waitingForTap }))
        } else {
            set(status)
        }
    }

    private fun scheduleReconcile() {
        if (reconcileTimer?.isActive == true) return
        val wait = reconcileDelay
        reconcileTimer = reconcileScope.launch(confined) {
            delay(wait)
            on {
                reconcileTimer = null
                reconcile()
            }
        }
    }

    /**
     * One observer for the current attempt and Android's sessions, including sessions left by a
     * previous process. Only an empty, successful observation can open admission to the installer.
     */
    private suspend fun reconcile(preflight: Attempt? = null): Boolean {
        if (reconciling) {
            reconcileAgain = true
            return false
        }
        val mine = attempt
        val state = mine?.state
        val session = mine?.session
        if (mine != preflight && (state == Attempt.State.VERIFYING || state == Attempt.State.COPYING || mine?.workerActive == true)) {
            scheduleReconcile()
            return false
        }
        fun stillHere() = attempt === mine && mine?.state == state && mine?.session == session
        reconciling = true
        try {
            val endingSession = session?.takeIf { state == Attempt.State.ENDING && it >= 0 && mine?.sessionGone == false }
            if (endingSession != null) {
                // Ask directly before listing. The list or a terminal reply still owns release.
                installerCall { runCatching { app.abandon(endingSession) } }
                if (!stillHere()) {
                    scheduleReconcile()
                    return false
                }
            }
            val held = installerCall { runCatching { app.sessions() }.getOrNull() }
            if (!stillHere()) {
                scheduleReconcile()
                return false
            }
            if (held == null) {
                holdSessions(Moment.Why.SESSIONS_UNKNOWN)
                scheduleReconcile()
                return false
            }
            val possible = held.toMutableSet()
            for (id in held) {
                if (id == session) continue
                val kept = installerCall { runCatching { app.abandon(id) }.getOrDefault(true) }
                if (!stillHere()) {
                    scheduleReconcile()
                    return false
                }
                if (!kept) possible.remove(id)
            }
            val waiting = possible.any { it != session || state == Attempt.State.ENDING } ||
                (mine != null && session != null && session in possible && state != Attempt.State.VERIFYING &&
                    elapsed() / 1_000_000 - mine.committedAt >= OVERDUE_MS)
            val wasHeld = sessionHold != null
            holdSessions(if (waiting) Moment.Why.SESSION_HELD else null)
            if (mine != null && session != null && session >= 0 && session !in possible) {
                end(mine, if (state == Attempt.State.COMMITTED) "Update: Android gave no answer for session $session and no longer holds it; the attempt ended" else "Update: Android no longer holds session $session; the attempt ended", gone = true)
            }
            if (possible.isEmpty() && attempt == null) {
                installingAtStart?.takeIf { it.version != app.installed }?.let { was ->
                    store.change { it.copy(installing = it.installing?.takeUnless { kept -> kept == was }) }
                }
                if (wasHeld) again()
            }
            if (possible.isNotEmpty() || attempt?.state == Attempt.State.ENDING) {
                scheduleReconcile()
            } else {
                reconcileTimer?.cancel()
                reconcileTimer = null
                reconcileDelay = BUSY_RECHECK_MS
            }
            return possible.isEmpty() && (preflight == null || attempt === preflight)
        } finally {
            reconciling = false
            if (reconcileTimer != null) reconcileDelay = (reconcileDelay * 2).coerceAtMost(OVERDUE_MS)
            if (reconcileAgain) {
                reconcileAgain = false
                on { reconcile() }
            }
        }
    }

    private suspend fun install(byHand: Boolean) {
        if (attempt != null || sessionHold != null) return
        if (reconciling) return later(BUSY_RECHECK_MS)
        val now = current ?: return
        val ready = store.kept.ready ?: return
        val mine = Attempt(now.offer, ready.sha256, ready.size, ready.file, byHand)
        if (now.offer.version.toString() != ready.version || !mine.authorises(now.asset.digest, now.asset.size)) {
            dropReady()
            return fetch(force = false)
        }
        gate.locked { attempt = mine }
        asked = false
        val file = File(folder, ready.file)
        try {
            if (!reconcile(preflight = mine) || mine.state == Attempt.State.ENDING) return
            if (!offers.allowed(mine.offer, beta)) {
                gate.locked { if (current === now) authoriseLocked(null) }
                withdrawFiles(null)
                set(Status.Idle(store.kept.upToDateAt))
                return
            }
            val refusal = installerCall {
                (if (file.isFile) verify(file, now, now.offer) else Verdict.Refusal.SIZE).also { app.windowDelayMs().takeIf { it > 0 }?.let { Thread.sleep(it) } }
            }
            if (mine.state == Attempt.State.ENDING || mine.state == Attempt.State.ENDED) return
            if (refusal != null) {
                if (current === now) {
                    dropReady()
                    refused(now, refusal)
                }
                return end(mine, "Update: the file failed its check before the install", Attempt.End.Refused)
            }
            val facts = withContext(io) { app.slow() }
            val waiting = lastLook(mine, facts)
            if (waiting != null) return end(mine, "Update: not installed after all: $waiting (looked again after the check)")
            noteNow("Update: installing ${now.offer.version} (${if (byHand) "Update now" else "by itself"})")
            set(Status.Installing(now.offer.version), trouble = null, heldBy = null)
            gate.locked { mine.state = Attempt.State.COPYING }
            val outcome = installerCall {
                app.commit(file, ready.sha256, opened = { session ->
                    gate.locked { mine.session = session }
                    store.change { it.copy(installing = UpdateStore.Installing(mine.version, app.installed, clock(), byHand, session, mine.sha256)) }
                }, committed = {
                    mine.state = Attempt.State.COMMITTED
                    mine.committedAt = elapsed() / 1_000_000
                }) { slow ->
                    lastCar = slow.car
                    lastLook(mine, slow, atCommit = true)
                }
            }
            if (mine.state == Attempt.State.ENDING || mine.state == Attempt.State.ENDED) return
            when (outcome) {
                is Committed.Done -> {
                    noteNow("Update: handed to Android (session ${outcome.session}; the last look and the commit held the gate ${outcome.heldMs} ms)")
                    if (gate.playWaited) note("Update: a Play arrived while the gate was held; it was carried out after")
                    scheduleReconcile()
                }
                is Committed.NotNow -> {
                    val reason = Moment.Why.IN_CAR.takeIf { outcome.why == CAR_CONTROLLER_VETO }
                    end(mine, "Update: not installed after all: ${outcome.why} (looked again before handing it to Android)", Attempt.End.Retry(reason))
                }
                Committed.NotTheBytes -> {
                    if (current === now) {
                        dropReady()
                        refused(now, Verdict.Refusal.CHECKSUM)
                    }
                    end(mine, "Update: ${mine.version} refused: the bytes handed to Android were not the bytes checked; the file was deleted", Attempt.End.Refused)
                }
            }
        } catch (stopped: kotlinx.coroutines.CancellationException) {
            throw stopped
        } catch (failed: Exception) {
            if (mine.state != Attempt.State.COMMITTED && mine.state != Attempt.State.AWAITING_CONFIRMATION) {
                end(mine, "Update: the install couldn't be started (${failed.javaClass.simpleName}); not tried again by itself until the app's next start or Update now", Attempt.End.Failed())
            } else {
                scheduleReconcile()
            }
        } finally {
            val done = gate.locked {
                mine.workerActive = false
                mine.state
            }
            if (done == Attempt.State.ENDING || done == Attempt.State.VERIFYING || done == Attempt.State.COPYING) end(mine, "")
        }
    }

    /**
     * The moment decided again from facts read now, and the core's word on the offer for the
     * channel as it is now, for `mine`: still the attempt, still the offer and the very file it
     * authorises. Null: install. Otherwise why not, in words for Diagnostics. Called on the
     * installer's thread, the last time under the gate ([InstallGate]): it reads only what is
     * held in memory, and `slow`, read before.
     */
    private fun lastLook(mine: Attempt, slow: Slow, atCommit: Boolean = false): String? {
        if (attempt !== mine || mine.state == Attempt.State.ENDING || mine.state == Attempt.State.ENDED) return "the attempt was ended"
        val now = current ?: return "no longer offered"
        if (now.offer != mine.offer || !mine.authorises(now.asset.digest, now.asset.size)) return "a different file is now offered for ${mine.version}"
        if (!offers.allowed(mine.offer, beta)) return "no longer allowed on ${channel(beta)}"
        if (atCommit && CarControllers.isConnected) return CAR_CONTROLLER_VETO
        val quick = app.quick()
        val reported = around
        val car = slow.car == Car.CONNECTED || quick.car || reported?.car == true
        val decided = Moment.decide(Moment.Now(
            ready = true, sounding = quick.sounding, car = car, carUnknown = slow.car == Car.UNKNOWN && !mine.byHand,
            peerPaused = gate.peerPausePending() || quick.peerPaused,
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

    /** Display only. A late installer call keeps running and retains its ownership. */
    private suspend fun <T> installerCall(call: () -> T): T {
        val message = scope.launch(display) {
            delay(60_000)
            installerWait.value = true
            try {
                awaitCancellation()
            } finally {
                installerWait.value = false
            }
        }
        return try {
            withContext(io) { call() }
        } finally {
            message.cancel()
        }
    }

    private fun channel(beta: Boolean) = if (beta) "Beta" else "Stable"

    /** A time as Diagnostics writes it: hours and minutes, UTC (nothing personal). */
    private fun clockTime(ms: Long): String = java.time.Instant.ofEpochMilli(ms).toString().substring(11, 16) + " UTC"

    companion object {
        private const val CAR_CONTROLLER_VETO = "in car (playback controller connected)"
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
