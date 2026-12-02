package org.medianexus.music.update

import android.content.Intent
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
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
         * Hands the file to Android (update/Installer.kt): copies it into a session, hashing it
         * as it goes; if the bytes are not `sha256`, or `lastLook` (the moment, decided again
         * from live facts) says no, the session is abandoned and nothing is committed.
         */
        fun commit(file: File, sha256: String, lastLook: () -> String?): Committed
        /** The facts the moment depends on, read now (not as last reported). */
        fun live(): Live
        /** Debug builds only, for walks: a pause after the check, to widen the window (0). */
        fun windowDelayMs(): Long = 0
        /** Sessions of this app's left open by a process that died. */
        fun abandonLeftOver()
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

    /** Facts read at the moment of asking: the player (sounding, or asked to play and not yet
     *  sounding), Android Auto (asked again, not as its last broadcast said), song downloads and
     *  writes in flight, and whether the app's screens are in front. */
    data class Live(val sounding: Boolean?, val car: Boolean?, val downloading: Boolean, val writing: Boolean, val onScreen: Boolean?)

    /** What became of handing the file to Android. */
    enum class Committed { COMMITTED, NOT_NOW, NOT_THE_BYTES }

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
        data class Confirm(val intent: Intent) : Question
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

    private var current: Current? = null
    private var download: Job? = null
    /** Null until the app has said how things stand: nothing is decided before. */
    @Volatile private var around: Around? = null
    private var asked = false
    /** The permission was asked for by a press of "Update now": granted, it installs at once. */
    private var permissionByHand = false
    /** The app's question about the permission was put, and not yet seen answered. */
    private var permissionAsking = false
    private var needsConfirming: Intent? = null
    /** When the music last stopped (elapsed ns), or null if none has played. */
    @Volatile private var quietSince: Long? = null
    private var quietCheck: Job? = null
    private var installing = false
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
     *  that died left behind is cleared, and a check goes out. */
    fun start() = on {
        val kept = store.kept
        kept.installing?.let { was ->
            if (was.version == app.installed) {
                note("Update: installed ${was.version} (was ${was.from}; ${if (was.byHand) "Update now" else "by itself"})")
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
        withContext(io) {
            runCatching { app.abandonLeftOver() }
            // A part file is never installed: whatever a killed process left is deleted.
            folder.mkdirs()
            val keep = store.kept.ready?.file
            folder.listFiles()?.filter { it.name != keep }?.forEach { it.delete() }
        }
        check(manual = false)
    }

    /** The app's screens came to the front: a check if the last was [RECHECK_MS] ago. */
    fun inFront() = on {
        if (checkFailed || clock() - store.kept.lastCheckAt >= RECHECK_MS) check(manual = false)
        else if (downloadFailures > 0 && download == null && store.kept.ready == null) fetch(force = false)
    }

    /** "Check for updates". */
    fun checkNow() = on { check(manual = true) }

    /** "Update channel": Stable takes back a beta on offer at once (even one downloading or
     *  downloaded); either drops checks already under way, and a check goes out at once. */
    fun choose(beta: Boolean) = on {
        store.change { it.copy(channel = if (beta) "beta" else "stable") }
        note("Update: channel ${if (beta) "Beta" else "Stable"}")
        if (offers.channelChanged(beta)) {
            note("Update: the beta on offer was taken back")
            withdraw()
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

    /** Android's answer to an install. */
    fun installAnswered(status: Int, confirm: Intent?) = on {
        installing = false
        when (status) {
            STATUS_SUCCESS -> note("Update: Android installed it")
            STATUS_PENDING_USER_ACTION -> {
                note("Update: Android asks for a tap to install")
                needsConfirming = confirm
                store.change { it.copy(installing = null) }
                current?.offer?.let { set(Status.Ready(it.version, it.beta, Moment.Why.NEEDS_CONFIRMING)) }
                decide()
            }
            else -> {
                note("Update: the install ${if (status == STATUS_FAILURE_ABORTED) "was declined" else "failed (Android's status $status)"}; not tried again by itself until the app's next start or Update now")
                store.change { it.copy(installing = null) }
                needsConfirming = null
                blocked = true
                current?.offer?.let { set(Status.Ready(it.version, it.beta, Moment.Why.DECLINED), Trouble.Install(status)) }
            }
        }
    }

    /** The new build was put in place (it runs this; [start] notes it). */
    fun replaced() = Unit

    // ---- checking ---------------------------------------------------------------------------

    private suspend fun check(manual: Boolean) {
        if (!manual && around?.offline == true) return
        if (download != null || installing) return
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
                    set(if (before is Status.Checking) Status.Idle(store.kept.upToDateAt) else restore(before), Trouble.Limited(answer.until))
                    return
                }
                checkFailed = true
                note("Update: the check failed (${answer.why.noted}${if (answer.status != 0) " ${answer.status}" else ""}${if (answer.detail.isNotEmpty()) ", ${answer.detail}" else ""})")
                set(if (before is Status.Checking) Status.Idle(store.kept.upToDateAt) else restore(before), Trouble.Check(answer.why, answer.status))
            }
            is Fetched.Ok -> {
                checkFailed = false
                val listed = answer.value.orEmpty()
                val offered = rules.choose(listed, app.installed, beta)
                // (A version whose code Android cannot hold is never offered: review of P41,
                // LATER 6; core is asked to refuse it too.)
                val chosen = offered?.takeIf { rules.versionCode(it.version)?.let { code -> code <= MAX_VERSION_CODE } == true }
                if (offered != null && chosen == null) note("Update: ${offered.version} passed over: no version code Android can hold")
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
                        if (answered.new) note("Update: checked ${channel(beta)}: ${if (offer.beta) "beta " else ""}${offer.version} found")
                        val replaced = current?.offer != offer
                        if (replaced) withdraw(keepReadyFor = offer.version to asset!!.digest)
                        current = Current(offer, asset!!)
                        if (shown.value.trouble is Trouble.Check) set(shown.value.status, trouble = null)
                        if (download == null) fetch(force = false) else set(shown.value.status)
                    }
                }
            }
        }
    }

    private fun restore(before: Status): Status = if (before is Status.Checking) Status.Idle(store.kept.upToDateAt) else before

    /** No offer any more (or another): a download for it is stopped, a file for it deleted. */
    private fun withdraw(keepReadyFor: Pair<Version, String?>? = null) {
        current = null
        download?.cancel()
        download = null
        val ready = store.kept.ready
        if (ready != null && (keepReadyFor == null || ready.version != keepReadyFor.first.toString() || ready.sha256 != keepReadyFor.second?.removePrefix("sha256:")?.lowercase())) dropReady()
        needsConfirming = null
        asked = false
    }

    private fun dropReady() {
        store.kept.ready?.let { File(folder, it.file).delete() }
        store.change { it.copy(ready = null) }
    }

    // ---- downloading ------------------------------------------------------------------------

    private suspend fun fetch(force: Boolean) {
        val now = current ?: return
        if (download != null || installing) return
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
                    part.delete()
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
                part.delete()
                offers.downloadDone(started, beta)
                throw stopped
            }
            download = null
            when (got) {
                is Fetched.Failed -> {
                    part.delete()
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
                        part.delete()
                        offers.downloadDone(started, beta)
                        return@launch refused(started, refusal)
                    }
                    val file = File(folder, "NexusMusic-Android-${started.version}.apk")
                    file.delete()
                    if (!part.renameTo(file)) {
                        part.delete()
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
        val now = Moment.Now(
            ready = status != null && store.kept.ready != null && !installing,
            sounding = around.sounding,
            car = around.car,
            downloading = app.downloading(),
            writing = app.writing(),
            onScreen = around.onScreen,
            asked = asked,
            mayInstall = app.mayInstall(),
            permissionAsked = store.kept.permissionAsked,
            needsConfirming = needsConfirming != null,
            quietForMs = quietSince?.let { (elapsed() - it) / 1_000_000 },
            blocked = blocked,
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
                val intent = needsConfirming ?: return
                needsConfirming = null
                asked = false
                note("Update: showing Android's confirmation")
                asking.value = Question.Confirm(intent)
            }
            is Moment.Decision.Wait -> {
                if (status == null) return
                val held = if (asked) decision.why else null
                if (asked && decision.why != Moment.Why.ON_SCREEN) note("Update now: waits (${decision.why.name.lowercase().replace('_', ' ')})")
                asked = false
                set(Status.Ready(status.version, status.beta, decision.why), heldBy = held)
                // Asked again when what holds it back may have gone, while the app runs: the
                // quiet after the music, a download or a write finishing. (Nothing else does.)
                val again = when (decision.why) {
                    Moment.Why.JUST_STOPPED -> (Moment.QUIET_MS - (now.quietForMs ?: 0)).coerceAtLeast(1_000)
                    Moment.Why.DOWNLOADING, Moment.Why.WRITING -> BUSY_RECHECK_MS
                    else -> null
                }
                quietCheck?.cancel()
                quietCheck = again?.let { wait ->
                    scope.launch(confined) {
                        delay(wait)
                        decide()
                    }
                }
            }
        }
    }

    /**
     * Hands the verified file to Android. **The moment is decided again from live facts after
     * the file is checked, and once more immediately before the session is committed** (review
     * of P41, M1): seconds pass while 60 MB are hashed and copied, and music may start, the car
     * connect, a download begin or the channel change meanwhile. Anything but "install" then
     * puts the update back to ready. `installing` is set before the first wait, so a second
     * trigger meanwhile starts nothing (no second check, no second session).
     */
    private suspend fun install(byHand: Boolean) {
        if (installing) return
        val now = current ?: return
        val ready = store.kept.ready ?: return
        val file = File(folder, ready.file)
        installing = true
        asked = false
        var committed = false
        try {
            // The core's word: still the offer, and a beta only while Beta is chosen.
            if (!offers.allowed(now.offer, beta)) {
                note("Update: ${now.offer.version} is no longer allowed on ${channel(beta)}; not installed")
                withdraw()
                set(Status.Idle(store.kept.upToDateAt))
                return
            }
            // The file is still the one verified.
            val refusal = withContext(io) {
                (if (file.isFile) verify(file, now, now.offer) else Verdict.Refusal.SIZE).also { app.windowDelayMs().takeIf { it > 0 }?.let { Thread.sleep(it) } }
            }
            if (refusal != null) {
                dropReady()
                refused(now.offer, refusal)
                return
            }
            // The moment again, as things are now.
            lastLook(byHand, now.offer)?.let { why ->
                note("Update: not installed after all: $why (looked again after the check)")
                set(Status.Ready(now.offer.version, now.offer.beta, null), heldBy = null)
                return
            }
            store.change { it.copy(installing = UpdateStore.Installing(now.offer.version.toString(), app.installed, clock(), byHand)) }
            noteNow("Update: installing ${now.offer.version} (${if (byHand) "Update now" else "by itself"})")
            set(Status.Installing(now.offer.version), trouble = null, heldBy = null)
            val outcome = withContext(io) { runCatching { app.commit(file, ready.sha256) { lastLook(byHand, now.offer) } } }
            outcome.exceptionOrNull()?.let { failed ->
                store.change { it.copy(installing = null) }
                blocked = true
                note("Update: the install couldn't be started (${failed.javaClass.simpleName}); not tried again by itself until the app's next start or Update now")
                set(Status.Ready(now.offer.version, now.offer.beta, Moment.Why.DECLINED), Trouble.Install(-1))
                return
            }
            when (outcome.getOrThrow()) {
                Committed.COMMITTED -> committed = true
                Committed.NOT_NOW -> {
                    store.change { it.copy(installing = null) }
                    noteNow("Update: not installed after all: ${lastLook(byHand, now.offer) ?: "the moment had passed"} (looked again before handing it to Android)")
                    set(Status.Ready(now.offer.version, now.offer.beta, null), heldBy = null)
                }
                Committed.NOT_THE_BYTES -> {
                    store.change { it.copy(installing = null) }
                    dropReady()
                    noteNow("Update: ${now.offer.version} refused: the bytes handed to Android were not the bytes checked; the file was deleted")
                    store.change { it.copy(refused = UpdateStore.Refused(now.offer.version.toString(), ready.sha256)) }
                    set(Status.Found(now.offer.version, now.offer.beta, Waiting.REFUSED_BEFORE), Trouble.Refused(Verdict.Refusal.CHECKSUM))
                }
            }
        } finally {
            if (!committed) installing = false
        }
    }

    /**
     * The moment decided again from live facts (the player, a fresh read of Android Auto,
     * downloads and writes, the screens, the permission) and the core's word on the offer for
     * the channel as it is now. Null: install. Otherwise why not, in words for Diagnostics.
     * Called on any thread (the last look runs inside the copy into Android's session).
     */
    private fun lastLook(byHand: Boolean, offer: Offer): String? {
        if (!offers.allowed(offer, beta)) return "no longer allowed on ${channel(beta)}"
        val live = app.live()
        val reported = around
        // (What could not be read now is taken as last reported.)
        val sounding = live.sounding ?: reported?.sounding ?: false
        val car = live.car ?: reported?.car ?: false
        val decided = Moment.decide(Moment.Now(
            ready = true, sounding = sounding, car = car, downloading = live.downloading, writing = live.writing,
            onScreen = live.onScreen ?: reported?.onScreen ?: false, asked = byHand, mayInstall = app.mayInstall(), permissionAsked = true,
            needsConfirming = false, quietForMs = if (sounding) 0 else quietSince?.let { (elapsed() - it) / 1_000_000 },
        ))
        // (Either kind: "Update now" pressed and then the app left is still an install.)
        if (decided is Moment.Decision.Install) return null
        val why = (decided as? Moment.Decision.Wait)?.why?.name?.lowercase()?.replace('_', ' ') ?: decided.toString()
        // (Whether Android Auto's own word had reached the app before this look: P41's question.)
        return if (car) "$why (Android Auto's broadcast had ${if (around?.car == true) "" else "not "}reached the app)" else why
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
