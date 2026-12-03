package org.medianexus.music.update

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The updater (update/Updater.kt) with the core's own `Offers` (through the library built for
 * this machine) and GitHub and Android answered here. The rules that choose a release are the
 * core's and are not here: [Answers] hands back the choice a test needs, by tag.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdaterTest {
    /** (No test here may hang the suite: one that runs past this fails, with where it was.) */
    @get:Rule val noHang: org.junit.rules.Timeout = org.junit.rules.Timeout.builder().withTimeout(90, java.util.concurrent.TimeUnit.SECONDS).withLookingForStuckThread(true).build()

    @get:Rule val temp = TemporaryFolder()

    private val ours = setOf("11".repeat(32))
    private val apk = "a real build".toByteArray()
    private val sha = sha256(apk)

    /** Choose by tag: the highest `vX.Y.Z` above the installed version, a pre-release only on
     *  Beta, its first asset. (A stand-in for the core's `choose`, for these tests only.) */
    private class Answers : UpdateRules {
        override fun checkAddress(beta: Boolean) = "https://api.example/releases${if (beta) "" else "/latest"}"
        override fun start(leg: Leg, address: String) = address
        override fun redirect(leg: Leg, current: String, location: String, followed: Int) = location
        override fun choose(listed: List<Listed>, installed: String, beta: Boolean): Chosen? {
            val mine = Version.of(installed) ?: return null
            return listed.withIndex()
                .filter { (_, it) -> !it.draft && (beta || !it.prerelease) && it.assets.isNotEmpty() }
                .mapNotNull { (i, it) -> Version.of(it.tag.removePrefix("v"))?.let { v -> Chosen(i, v, it.prerelease, 0) } }
                .filter { it.version > mine }
                .maxByOrNull { it.version }
        }
        override fun versionCode(version: Version) = version.major * 1_000_000L + version.minor * 1_000L + version.patch
    }

    /** GitHub: what each channel lists, and what a download gives. */
    private inner class GitHub : Source {
        var listed = mutableMapOf<Boolean, Fetched<List<Listed>?>>(false to Fetched.Ok(emptyList()), true to Fetched.Ok(emptyList()))
        var hold: CompletableDeferred<Unit>? = null
        var bytes: ByteArray = apk
        var failDownload: Failure? = null
        var downloads = 0
        var checks = mutableListOf<Boolean>()
        override suspend fun details(beta: Boolean): Fetched<List<Listed>?> {
            checks += beta
            val held = hold
            hold = null
            val answer = listed.getValue(beta)
            held?.await()
            return answer
        }
        override suspend fun download(asset: Asset, into: File, progress: (Long) -> Unit): Fetched<String> {
            downloads++
            failDownload?.let { return Fetched.Failed(it) }
            into.writeBytes(bytes)
            progress(bytes.size.toLong())
            return Fetched.Ok(sha256(bytes))
        }
    }

    private inner class Phone(prerelease: Boolean = false) : Updater.AppSide {
        override val installed = "0.9.0"
        override val builtAsBeta = prerelease
        override val packageName = "org.medianexus.music"
        var read = Apk.Read("org.medianexus.music", 9001, "0.9.1", ours)
        var may = true
        var downloadingSongs = false
        var writingNow = false
        var space = Long.MAX_VALUE
        var notifications = true
        val told = mutableListOf<String>()
        var cleared = 0
        val committed = mutableListOf<String>()
        val committedSha = java.util.Collections.synchronizedList(mutableListOf<String>())
        /** Facts read now: the player (with a Play on its way), the car's provider, the screens. */
        var liveSounding = false
        var peerPaused = false
        var liveCar = Car.NOT_CONNECTED
        var collectorCar = false
        var liveOnScreen = false
        /** The gate whose Plays on their way count as sounding (the app's [InstallGate]). */
        var gate: InstallGate? = null
        /** Runs inside the check of the file, and inside the copy into the session. */
        var duringCheck: (() -> Unit)? = null
        var duringCopy: (() -> Unit)? = null
        /** The bytes the copy into the session saw, if not the file's. */
        var copiedSha: String? = null
        var sessions = 0
        /** Android's sessions of this app (committed, not yet answered), and the ones it keeps
         *  when asked to abandon them. */
        val held = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val keeps = mutableSetOf<Int>()
        val abandoned = mutableListOf<Int>()
        var lastSession = -1
        var slowReads = 0
        var modelSessions = false
        var listingFails = false
        var beforeListing: (() -> Unit)? = null
        var mostHeld = 0
        var afterCommit: (() -> Unit)? = null
        var beforeRecord: (() -> Unit)? = null
        override fun installedCode() = 9000L
        override fun signers() = ours
        override fun read(file: File) = read.also { duringCheck?.invoke() }
        override fun mayInstall() = may
        override fun slow() = Updater.Slow(liveCar, may).also { slowReads++ }
        override fun quick() = Updater.Quick(liveSounding || gate?.playPending() == true, downloadingSongs, writingNow, liveOnScreen, collectorCar, peerPaused)
        /** As the installer: the session, the copy, the slow facts, then the last look and the
         *  commit under the gate. */
        override fun commit(file: File, sha256: String, opened: (Int) -> Unit, handedOff: (Int) -> Unit, lastLook: (Updater.Slow) -> String?): Updater.Committed {
            sessions++
            val id = 100 + sessions
            lastSession = id
            if (modelSessions) {
                held += id
                mostHeld = maxOf(mostHeld, held.size)
            }
            beforeRecord?.invoke()
            opened(id)
            // (The bytes are read into the session first, as the installer does, then the rest.)
            val copied = copiedSha ?: sha256(file.readBytes())
            duringCopy?.invoke()
            if (copied != sha256) {
                if (modelSessions) abandon(id)
                return Updater.Committed.NotTheBytes
            }
            val facts = slow()
            val why = (gate ?: InstallGate()).commit {
                lastLook(facts) ?: run {
                    committed += file.name
                    committedSha += copied
                    if (!modelSessions) held += id
                    handedOff(id)
                    null
                }
            }
            if (why != null) {
                if (modelSessions) abandon(id)
                return Updater.Committed.NotNow(why)
            }
            afterCommit?.invoke()
            return Updater.Committed.Done(id, 0)
        }
        override fun sessions(): List<Int> {
            beforeListing?.invoke()
            if (listingFails) throw java.io.IOException("The installer did not answer")
            return synchronized(held) { held.toList() }
        }
        override fun abandon(session: Int): Boolean {
            abandoned += session
            if (session in keeps) return true
            held.remove(session)
            return false
        }
        override fun downloading() = downloadingSongs
        override fun writing() = writingNow
        override fun spaceFor(folder: File) = space
        override fun tellUpdated(version: String) = notifications.also { if (it) told += version }
        override fun clearUpdated() {
            cleared++
        }
    }

    private fun release(version: String, beta: Boolean, digest: String? = "sha256:$sha") = Listed(
        "v$version", beta, false,
        listOf(Asset("NexusMusic-Android-$version.apk", "https://site.example/download/v$version/NexusMusic-Android-$version.apk", apk.size.toLong(), digest)),
        "https://site.example/releases/tag/v$version",
    )

    private val notes = mutableListOf<String>()
    private val made = mutableListOf<CoreOffers>()

    @After
    fun close() = made.forEach { it.close() }

    private fun TestScope.updater(
        github: GitHub,
        phone: Phone,
        store: File = File(temp.root, "state.json"),
        folder: File = File(temp.root, "update"),
        scope: kotlinx.coroutines.CoroutineScope = this,
        io: kotlinx.coroutines.CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ): Updater {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val offers = CoreOffers().also { made += it }
        val gate = phone.gate ?: InstallGate { testScheduler.currentTime }.also { phone.gate = it }
        return Updater(
            gate = gate,
            rules = Answers(), offers = offers, source = github, store = UpdateStore(store), folder = folder, app = phone,
            scope = scope, clock = { testScheduler.currentTime + 1_700_000_000_000 }, elapsed = { testScheduler.currentTime * 1_000_000 },
            // (The check and the copy on a dispatcher of their own, as on the phone: whatever is
            // asked of the updater meanwhile runs between, as the review of P41 asked.)
            note = { notes += it }, reconcileScope = backgroundScope, io = io, confined = dispatcher, display = dispatcher,
        )
    }

    private val offScreenWifi = Updater.Around(onScreen = false, connected = true, unmetered = true)
    private val onScreenWifi = offScreenWifi.copy(onScreen = true)

    @Test
    fun a_prerelease_build_starts_on_beta_a_stable_one_on_stable_and_a_choice_is_kept() = runTest {
        assertFalse(updater(GitHub(), Phone(prerelease = false)).beta)
        val store = File(temp.root, "kept.json")
        val beta = updater(GitHub(), Phone(prerelease = true), store)
        assertTrue(beta.beta)
        beta.choose(false)
        advanceUntilIdle()
        assertFalse(updater(GitHub(), Phone(prerelease = true), store).beta)
    }

    @Test
    fun found_downloaded_verified_and_installed_by_itself_off_screen() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val phone = Phone()
        val updater = updater(github, phone)
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertEquals(Updater.Status.Ready(Version(0, 9, 1), false, Moment.Why.ON_SCREEN), updater.view.value.status)
        assertTrue(File(temp.root, "update/NexusMusic-Android-0.9.1.apk").isFile)
        assertTrue(phone.committed.isEmpty())
        // Left the app: it installs.
        updater.around(offScreenWifi)
        advanceUntilIdle()
        assertEquals(listOf("NexusMusic-Android-0.9.1.apk"), phone.committed)
        assertTrue(notes.toString(), notes.containsAll(listOf("Update: checked Stable: 0.9.1 found", "Update: downloading 0.9.1", "Update: 0.9.1 downloaded and verified", "Update: installing 0.9.1 (by itself)")))
    }

    @Test
    fun never_while_sounding_then_a_minute_after_the_music_stops() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val phone = Phone()
        val updater = updater(github, phone)
        updater.around(offScreenWifi.copy(sounding = true))
        updater.start()
        advanceUntilIdle()
        assertEquals(Moment.Why.SOUNDING, (updater.view.value.status as Updater.Status.Ready).why)
        updater.around(offScreenWifi)
        advanceTimeBy(30_000)
        assertTrue(phone.committed.isEmpty())
        advanceTimeBy(31_000)
        advanceUntilIdle()
        assertEquals(1, phone.committed.size)
    }

    @Test
    fun not_in_the_car_nor_during_a_song_download_or_a_write() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val phone = Phone().apply { downloadingSongs = true }
        val updater = updater(github, phone)
        updater.around(offScreenWifi.copy(car = true))
        updater.start()
        advanceUntilIdle()
        assertEquals(Moment.Why.IN_CAR, (updater.view.value.status as Updater.Status.Ready).why)
        updater.around(offScreenWifi)
        advanceTimeBy(1_000)
        assertEquals(Moment.Why.DOWNLOADING, (updater.view.value.status as Updater.Status.Ready).why)
        phone.downloadingSongs = false
        phone.writingNow = true
        advanceTimeBy(Updater.BUSY_RECHECK_MS + 1)
        assertEquals(Moment.Why.WRITING, (updater.view.value.status as Updater.Status.Ready).why)
        assertTrue(phone.committed.isEmpty())
        phone.writingNow = false
        advanceTimeBy(Updater.BUSY_RECHECK_MS + 1)
        advanceUntilIdle()
        assertEquals(1, phone.committed.size)
    }

    @Test
    fun update_now_installs_at_once_on_screen_and_says_why_it_waits_while_music_sounds() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val phone = Phone()
        val updater = updater(github, phone)
        updater.around(onScreenWifi.copy(sounding = true))
        updater.start()
        advanceUntilIdle()
        updater.updateNow()
        advanceUntilIdle()
        assertEquals(Moment.Why.SOUNDING, updater.view.value.heldBy)
        assertTrue(phone.committed.isEmpty())
        updater.around(onScreenWifi)
        advanceUntilIdle()
        assertTrue("a press is answered once, not kept", phone.committed.isEmpty())
        updater.updateNow()
        advanceUntilIdle()
        assertEquals(1, phone.committed.size)
    }

    @Test
    fun on_mobile_data_it_waits_and_says_so_and_download_now_overrides() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val updater = updater(github, Phone())
        updater.around(onScreenWifi.copy(unmetered = false))
        updater.start()
        advanceUntilIdle()
        assertEquals(Updater.Status.Found(Version(0, 9, 1), false, Updater.Waiting.WIFI), updater.view.value.status)
        assertEquals(0, github.downloads)
        updater.downloadNow()
        advanceUntilIdle()
        assertEquals(1, github.downloads)
        assertTrue(updater.view.value.status is Updater.Status.Ready)
    }

    @Test
    fun wifi_coming_back_starts_a_download_that_waited_for_it() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val updater = updater(github, Phone())
        updater.around(onScreenWifi.copy(unmetered = false))
        updater.start()
        advanceUntilIdle()
        updater.around(onScreenWifi)
        advanceUntilIdle()
        assertTrue(updater.view.value.status is Updater.Status.Ready)
    }

    @Test
    fun stable_does_not_see_a_prerelease_beta_finds_it_at_once_and_back_to_stable_never_installs_it() = runTest {
        val github = GitHub().apply {
            listed[false] = Fetched.Ok(emptyList())
            listed[true] = Fetched.Ok(listOf(release("0.9.1", true)))
        }
        val phone = Phone()
        val updater = updater(github, phone)
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertTrue(updater.view.value.status is Updater.Status.Idle)
        updater.choose(true)
        advanceUntilIdle()
        assertEquals(Updater.Status.Ready(Version(0, 9, 1), true, Moment.Why.ON_SCREEN), updater.view.value.status)
        updater.choose(false)
        advanceUntilIdle()
        assertTrue(updater.view.value.status is Updater.Status.Idle)
        assertFalse("the beta's file is deleted", File(temp.root, "update/NexusMusic-Android-0.9.1.apk").exists())
        updater.around(offScreenWifi)
        updater.updateNow()
        advanceUntilIdle()
        assertTrue(phone.committed.isEmpty())
        assertTrue(notes.contains("Update: the beta on offer was taken back"))
    }

    @Test
    fun a_check_answered_after_the_channel_changed_is_dropped() = runTest {
        val gate = CompletableDeferred<Unit>()
        val github = GitHub().apply {
            listed[false] = Fetched.Ok(listOf(release("0.9.2", false)))
            listed[true] = Fetched.Ok(emptyList())
            hold = gate
        }
        val updater = updater(github, Phone())
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        // The Stable check is out; Beta is chosen, and its check (nothing) answers first.
        updater.choose(true)
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(false, true), github.checks)
        // The late Stable answer offered nothing: the Beta check's answer stands.
        assertTrue(updater.view.value.status.toString(), updater.view.value.status is Updater.Status.Idle)
        assertEquals(0, github.downloads)
    }

    @Test
    fun each_refusal_deletes_the_file_and_says_why() = runTest {
        val cases = listOf<Pair<String, (GitHub, Phone) -> Unit>>(
            "not the SHA-256 the release states" to { github, _ -> github.bytes = "a real buile".toByteArray() },
            "signed with another certificate than this app" to { _, phone -> phone.read = phone.read.copy(signers = setOf("22".repeat(32))) },
            "older than the version installed" to { _, phone -> phone.read = phone.read.copy(versionCode = 25, versionName = "0.8.0-test10") },
            "the version already installed" to { _, phone -> phone.read = phone.read.copy(versionCode = 9000, versionName = "0.9.0") },
            "another app's package" to { _, phone -> phone.read = phone.read.copy(packageName = "org.example.other") },
        )
        for ((why, spoil) in cases) {
            notes.clear()
            val root = temp.newFolder()
            val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
            val phone = Phone()
            spoil(github, phone)
            val updater = updater(github, phone, File(root, "state.json"), File(root, "update"))
            updater.around(offScreenWifi)
            updater.start()
            advanceUntilIdle()
            assertTrue(why, notes.contains("Update: 0.9.1 refused: $why; the file was deleted"))
            assertEquals(why, emptyList<String>(), File(root, "update").list().orEmpty().toList())
            assertTrue(why, phone.committed.isEmpty())
            assertEquals(why, Updater.Status.Found(Version(0, 9, 1), false, Updater.Waiting.REFUSED_BEFORE), updater.view.value.status)
            // Not downloaded again by itself at the next check; Download now does.
            updater.checkNow()
            advanceUntilIdle()
            assertEquals(why, 1, github.downloads)
        }
    }

    @Test
    fun a_refused_asset_does_not_suppress_a_corrected_size_at_the_same_version_and_digest() = runTest {
        val corrected = release("0.9.1", false)
        val wrongSize = corrected.copy(assets = corrected.assets.map { it.copy(size = it.size + 1) })
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(wrongSize)) }
        val phone = Phone()
        val updater = updater(github, phone)
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertEquals(Updater.Waiting.REFUSED_BEFORE, (updater.view.value.status as Updater.Status.Found).waitingFor)

        github.listed[false] = Fetched.Ok(listOf(corrected))
        updater.checkNow()
        advanceUntilIdle()

        assertEquals(2, github.downloads)
        assertTrue(updater.view.value.status is Updater.Status.Ready)
    }

    @Test
    fun a_cut_download_never_leaves_a_file_and_starts_again_when_the_network_returns() = runTest {
        val github = GitHub().apply {
            listed[false] = Fetched.Ok(listOf(release("0.9.1", false)))
            failDownload = Failure.INTERRUPTED
        }
        val updater = updater(github, Phone())
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertEquals(emptyList<String>(), File(temp.root, "update").list().orEmpty().toList())
        assertTrue(notes.contains("Update: the download of 0.9.1 failed (the download was interrupted)"))
        updater.around(onScreenWifi.copy(connected = false, unmetered = false))
        advanceUntilIdle()
        github.failDownload = null
        updater.around(onScreenWifi)
        advanceUntilIdle()
        assertTrue(updater.view.value.status is Updater.Status.Ready)
    }

    @Test
    fun a_failed_download_is_tried_again_after_30_s_and_at_the_front() = runTest {
        val github = GitHub().apply {
            listed[false] = Fetched.Ok(listOf(release("0.9.1", false)))
            failDownload = Failure.NETWORK
        }
        val updater = updater(github, Phone())
        updater.around(onScreenWifi)
        updater.start()
        advanceTimeBy(1_000)
        assertEquals(1, github.downloads)
        advanceTimeBy(Updater.RETRIES_MS[0] + 1)
        assertEquals(2, github.downloads)
        advanceTimeBy(Updater.RETRIES_MS[1] + 1)
        assertEquals(3, github.downloads)
        advanceUntilIdle()
        assertEquals("no more by itself", 3, github.downloads)
        github.failDownload = null
        updater.inFront()
        advanceUntilIdle()
        assertEquals(4, github.downloads)
        assertTrue(updater.view.value.status is Updater.Status.Ready)
    }

    /** Review of P41, M1: music that starts, the car that connects, a download that begins or
     *  Stable chosen while the file is being checked (seconds on a phone) stops the install. */
    @Test
    fun what_changes_while_the_file_is_checked_is_seen_before_anything_is_handed_to_android() = runTest {
        val changes = listOf<Pair<String, (Phone) -> Unit>>(
            "music started" to { it.liveSounding = true },
            "a Play pressed, the player not yet past idle" to { it.gate!!.playAsked() },
            "the car connected" to { it.liveCar = Car.CONNECTED },
            "Android Auto could not be asked" to { it.liveCar = Car.UNKNOWN },
            "a song download began" to { it.downloadingSongs = true },
            "a write began" to { it.writingNow = true },
            "the app came on screen" to { it.liveOnScreen = true },
        )
        for ((what, change) in changes) {
            notes.clear()
            val root = temp.newFolder()
            val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
            val phone = Phone()
            // (Each case's updater on a scope of its own, stopped at the case's end: what holds
            // it back stays, and it would look again every few seconds for ever.)
            val case = kotlinx.coroutines.Job(coroutineContext[kotlinx.coroutines.Job])
            val updater = updater(github, phone, File(root, "state.json"), File(root, "update"), kotlinx.coroutines.CoroutineScope(coroutineContext + case))
            updater.around(onScreenWifi)
            updater.start()
            advanceUntilIdle()
            // Ready; the app leaves the screen: the install begins, and the check runs...
            phone.duringCheck = { change(phone) }
            updater.around(offScreenWifi)
            // (What holds it back stays: looked at again every few seconds, never installed.)
            advanceTimeBy(30_000)
            assertTrue(what, phone.committed.isEmpty())
            assertEquals(what, 0, phone.sessions)
            assertTrue(what + notes, notes.any { it.startsWith("Update: not installed after all:") })
            assertTrue(what, updater.view.value.status is Updater.Status.Ready)
            case.cancel()
        }
    }

    @Test
    fun what_changes_while_the_file_is_copied_into_android_s_session_is_seen_before_the_commit() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val phone = Phone()
        val updater = updater(github, phone)
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        phone.duringCopy = { phone.liveCar = Car.CONNECTED }
        updater.around(offScreenWifi)
        advanceTimeBy(30_000)
        assertEquals(1, phone.sessions)
        assertTrue(phone.committed.isEmpty())
        assertTrue(notes.toString(), notes.any { it.startsWith("Update: not installed after all: in car") && it.endsWith("(looked again before handing it to Android)") })
        assertTrue(updater.view.value.status is Updater.Status.Ready)
        // The car gone, the next moment installs.
        phone.duringCopy = null
        phone.liveCar = Car.NOT_CONNECTED
        updater.around(offScreenWifi.copy(connected = false))
        updater.around(offScreenWifi)
        advanceUntilIdle()
        assertEquals(1, phone.committed.size)
    }

    @Test
    fun a_beta_is_not_installed_when_stable_is_chosen_while_it_is_checked() = runTest {
        val github = GitHub().apply { listed[true] = Fetched.Ok(listOf(release("0.9.1", true))) }
        val phone = Phone(prerelease = true)
        val updater = updater(github, phone)
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertTrue(updater.view.value.status is Updater.Status.Ready)
        // Stable chosen while the check runs (the core takes the beta back at once).
        phone.duringCheck = { made.last().channelChanged(false) }
        updater.around(offScreenWifi)
        advanceUntilIdle()
        assertTrue(phone.committed.isEmpty())
        assertEquals(0, phone.sessions)
    }

    @Test
    fun a_second_trigger_during_the_check_starts_no_second_check_or_session() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val phone = Phone()
        val updater = updater(github, phone)
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        var checks = 0
        phone.duringCheck = {
            checks++
            updater.updateNow()
            updater.around(offScreenWifi.copy(unmetered = false))
            updater.around(offScreenWifi)
        }
        updater.around(offScreenWifi)
        advanceUntilIdle()
        assertEquals(1, checks)
        assertEquals(1, phone.sessions)
        assertEquals(1, phone.committed.size)
    }

    /** Review of P41, M2: the bytes copied into the session are the bytes checked. */
    @Test
    fun bytes_that_change_between_the_check_and_the_session_are_refused_and_deleted() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val phone = Phone().apply { copiedSha = "00".repeat(32) }
        val updater = updater(github, phone)
        updater.around(offScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertTrue(phone.committed.isEmpty())
        assertTrue(notes.contains("Update: 0.9.1 refused: the bytes handed to Android were not the bytes checked; the file was deleted"))
        assertEquals(emptyList<String>(), File(temp.root, "update").list().orEmpty().toList())
    }

    /** Review of P41, M3: a declined or failed install is not tried again by itself. */
    @Test
    fun a_declined_install_is_not_tried_again_by_itself_until_update_now() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val phone = Phone()
        val updater = updater(github, phone)
        updater.around(offScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertEquals(1, phone.committed.size)
        phone.held.clear()
        updater.installAnswered(phone.lastSession, Updater.STATUS_FAILURE_ABORTED, null)
        advanceUntilIdle()
        for (i in 1..3) {
            updater.around(onScreenWifi)
            updater.around(offScreenWifi)
            advanceTimeBy(Updater.BUSY_RECHECK_MS * 2)
        }
        advanceUntilIdle()
        assertEquals("nothing again by itself", 1, phone.committed.size)
        assertEquals(Moment.Why.DECLINED, (updater.view.value.status as Updater.Status.Ready).why)
        updater.around(onScreenWifi)
        updater.updateNow()
        advanceUntilIdle()
        assertEquals(2, phone.committed.size)
    }

    @Test
    fun a_release_stating_more_than_any_build_could_be_is_not_downloaded() = runTest {
        val github = GitHub().apply {
            listed[false] = Fetched.Ok(listOf(release("0.9.1", false).let { it.copy(assets = it.assets.map { a -> a.copy(size = Updater.MAX_APK_BYTES + 1) }) }))
        }
        val updater = updater(github, Phone())
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertEquals(0, github.downloads)
        assertTrue(notes.toString(), notes.contains("Update: a release was passed over: its APK is larger than any build"))
    }

    /** Review of P41, round 2: what can never be installed is taken out before the choice, so a
     *  lower release that can still is offered. */
    @Test
    fun a_release_that_can_never_be_installed_does_not_hide_a_lower_one_that_can() = runTest {
        val github = GitHub().apply {
            listed[false] = Fetched.Ok(listOf(
                release("2200.0.0", false),
                release("0.9.3", false).let { it.copy(assets = it.assets.map { a -> a.copy(size = Updater.MAX_APK_BYTES + 1) }) },
                release("0.9.2", false),
            ))
        }
        val updater = updater(github, Phone().apply { read = read.copy(versionCode = 9002, versionName = "0.9.2") })
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertEquals(Updater.Status.Ready(Version(0, 9, 2), false, Moment.Why.ON_SCREEN), updater.view.value.status)
    }

    @Test
    fun a_version_whose_code_android_cannot_hold_is_never_offered() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("2200.0.0", false))) }
        val updater = updater(github, Phone())
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertEquals(0, github.downloads)
        assertTrue(notes.toString(), notes.contains("Update: v2200.0.0 passed over: no version code Android can hold"))
    }

    /** GitHub's rate limit (the lead's rule, 2 Dec): not asked again before the time it gave,
     *  by itself or by "Check for updates"; not a failure to retry. */
    @Test
    fun github_s_rate_limit_is_waited_out_and_check_for_updates_answers_without_asking() = runTest(timeout = kotlin.time.Duration.parse("20s")) {
        val until = testScheduler.currentTime + 1_700_000_000_000 + 600_000
        val github = GitHub().apply { listed[false] = Fetched.Failed(Failure.RATE_LIMITED, 403, until = until) }
        val updater = updater(github, Phone())
        updater.around(onScreenWifi)
        updater.start()
        advanceTimeBy(1_000)
        assertEquals(1, github.checks.size)
        assertEquals(Updater.Trouble.Limited(until), updater.view.value.trouble)
        // Nothing asks again before the time: the front, the network back, "Check for updates".
        updater.inFront()
        updater.around(onScreenWifi.copy(connected = false))
        updater.around(onScreenWifi)
        updater.checkNow()
        advanceTimeBy(5 * 60_000)
        assertEquals(1, github.checks.size)
        assertTrue(notes.any { it.startsWith("Update: Check for updates answered without asking: GitHub is limiting requests") })
        // Just after it, one check by itself (and nothing more at the front).
        github.listed[false] = Fetched.Ok(listOf(release("0.9.1", false)))
        advanceTimeBy(6 * 60_000)
        assertEquals(2, github.checks.size)
        updater.inFront()
        advanceUntilIdle()
        assertEquals(2, github.checks.size)
        assertTrue(updater.view.value.status is Updater.Status.Ready)
    }

    @Test
    fun what_a_killed_process_left_is_cleared_at_the_next_start() = runTest {
        val folder = File(temp.root, "update").apply { mkdirs() }
        File(folder, "NexusMusic-Android-0.9.1.apk.part").writeBytes(apk.copyOf(4))
        File(folder, "stray").writeText("x")
        val updater = updater(GitHub(), Phone(), folder = folder)
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        // (A download cut short stays, to be carried on from; it is never installed.)
        assertEquals(listOf("NexusMusic-Android-0.9.1.apk.part"), folder.list().orEmpty().toList())
    }

    @Test
    fun a_verified_file_kept_from_before_is_used_again_and_not_downloaded() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val store = File(temp.root, "state.json")
        val first = updater(github, Phone(), store)
        first.around(onScreenWifi)
        first.start()
        advanceUntilIdle()
        assertEquals(1, github.downloads)
        val again = updater(github, Phone(), store)
        again.around(onScreenWifi)
        again.start()
        advanceUntilIdle()
        assertEquals(1, github.downloads)
        assertTrue(again.view.value.status is Updater.Status.Ready)
    }

    @Test
    fun the_permission_is_asked_once_and_after_a_refusal_only_by_update_now() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val phone = Phone().apply { may = false }
        val updater = updater(github, phone)
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertEquals(Updater.Question.Permission, updater.questions.value)
        updater.questionTaken()
        // Refused (came back without it): nothing nags, on screen or off.
        updater.permissionMaybeChanged()
        updater.around(offScreenWifi)
        updater.around(onScreenWifi)
        advanceUntilIdle()
        assertNull(updater.questions.value)
        assertTrue(phone.committed.isEmpty())
        updater.updateNow()
        advanceUntilIdle()
        assertEquals(Updater.Question.Permission, updater.questions.value)
        updater.questionTaken()
        // Granted after Update now: it installs at once.
        phone.may = true
        updater.permissionMaybeChanged()
        advanceUntilIdle()
        assertEquals(1, phone.committed.size)
    }

    @Test
    fun an_install_that_needs_a_tap_waits_for_the_app_to_be_on_screen() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val phone = Phone()
        val updater = updater(github, phone)
        updater.around(offScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertEquals(1, phone.committed.size)
        val confirm = android.content.Intent()
        updater.installAnswered(phone.lastSession, Updater.STATUS_PENDING_USER_ACTION, confirm)
        advanceUntilIdle()
        assertNull("nothing is shown over another app or the lock screen", updater.questions.value)
        phone.liveOnScreen = true
        updater.around(onScreenWifi)
        advanceUntilIdle()
        assertEquals(Updater.Question.Confirm(phone.lastSession), updater.questions.value)
        assertNull("not with the phone locked", updater.confirmation(phone.lastSession, unlocked = false))
        assertEquals(confirm, updater.confirmation(phone.lastSession, unlocked = true))
    }

    private fun TestScope.afterInstall(byHand: Boolean, phone: Phone): Updater {
        val store = File(temp.newFolder(), "state.json")
        UpdateStore(store).change { it.copy(installing = UpdateStore.Installing("0.9.0", "0.8.9", 1, byHand)) }
        return updater(GitHub(), phone, store)
    }

    @Test
    fun after_update_now_he_is_told_once_if_the_app_did_not_come_back_by_itself() = runTest {
        val phone = Phone()
        val updater = afterInstall(byHand = true, phone)
        updater.around(offScreenWifi)
        updater.start()
        advanceTimeBy(Updater.CAME_BACK_MS - 1)
        assertTrue(phone.told.isEmpty())
        advanceUntilIdle()
        assertEquals(listOf("0.9.0"), phone.told)
        assertTrue(notes.contains("Update: told by a notification that 0.9.0 is in place"))
        // Opened: the notification goes.
        updater.around(onScreenWifi)
        advanceUntilIdle()
        assertEquals(1, phone.cleared)
    }

    @Test
    fun not_told_when_android_opened_the_app_again_nor_after_an_install_made_by_itself() = runTest {
        val reopened = Phone()
        val updater = afterInstall(byHand = true, reopened)
        updater.around(offScreenWifi)
        updater.start()
        advanceTimeBy(2_000)
        updater.around(onScreenWifi) // Android 17 opened it.
        advanceUntilIdle()
        assertTrue(reopened.told.isEmpty())
        assertTrue(notes.contains("Update: the app came back by itself after the install"))
        val quiet = Phone()
        val byItself = afterInstall(byHand = false, quiet)
        byItself.around(offScreenWifi)
        byItself.start()
        advanceUntilIdle()
        assertTrue(quiet.told.isEmpty())
    }

    @Test
    fun notifications_not_allowed_means_nothing_more_is_done() = runTest {
        val phone = Phone().apply { notifications = false }
        val updater = afterInstall(byHand = true, phone)
        updater.around(offScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertTrue(phone.told.isEmpty())
        assertTrue(notes.contains("Update: not told that 0.9.0 is in place (notifications are not allowed)"))
    }

    @Test
    fun an_install_noted_at_the_next_start() = runTest {
        val store = File(temp.root, "state.json")
        UpdateStore(store).change { it.copy(installing = UpdateStore.Installing("0.9.0", "0.8.9", 1, byHand = false)) }
        val updater = updater(GitHub(), Phone(), store)
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertTrue(notes.contains("Update: installed 0.9.0 (was 0.8.9; by itself)"))
        assertNull(UpdateStore(store).kept.installing)
    }

    @Test
    fun no_space_for_the_file_is_said_and_nothing_is_downloaded() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val phone = Phone().apply { space = 1_000 }
        val updater = updater(github, phone)
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertEquals(0, github.downloads)
        assertEquals(Updater.Trouble.Download(Failure.NO_SPACE, 0), updater.view.value.trouble)
        assertTrue(notes.toString(), notes.any { it.startsWith("Update: no space to download 0.9.1") })
        // Room made: Download now goes.
        phone.space = Long.MAX_VALUE
        updater.downloadNow()
        advanceUntilIdle()
        assertTrue(updater.view.value.status is Updater.Status.Ready)
    }

    @Test
    fun a_failed_check_is_tried_again_when_the_network_returns_and_at_the_front() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Failed(Failure.NETWORK) }
        val updater = updater(github, Phone())
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        updater.inFront()
        advanceUntilIdle()
        assertEquals(2, github.checks.size)
        github.listed[false] = Fetched.Ok(listOf(release("0.9.1", false)))
        updater.around(onScreenWifi.copy(connected = false))
        updater.around(onScreenWifi)
        advanceUntilIdle()
        assertEquals(3, github.checks.size)
        assertTrue(updater.view.value.status is Updater.Status.Ready)
        // Once a check has answered, coming to the front within six hours asks nothing.
        updater.inFront()
        advanceUntilIdle()
        assertEquals(3, github.checks.size)
    }

    @Test
    fun offline_mode_sends_no_check_by_itself_but_check_for_updates_does() = runTest {
        val github = GitHub()
        val updater = updater(github, Phone())
        updater.around(onScreenWifi.copy(offline = true))
        updater.start()
        advanceUntilIdle()
        assertTrue(github.checks.isEmpty())
        updater.checkNow()
        advanceUntilIdle()
        assertEquals(listOf(false), github.checks)
    }


    // ---- the attempt (review of P41, round 2) --------------------------------------------------

    private fun TestScope.readyOffScreenWaiting(phone: Phone, github: GitHub = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }): Updater {
        val updater = updater(github, phone)
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertTrue(updater.view.value.status is Updater.Status.Ready)
        return updater
    }

    @Test
    fun a_ready_update_keeps_waiting_during_a_peer_pause_and_update_now_waits_too() = runTest {
        val phone = Phone()
        val updater = readyOffScreenWaiting(phone)
        updater.around(onScreenWifi.copy(sounding = true))
        runCurrent()
        phone.peerPaused = true
        updater.around(offScreenWifi)
        advanceTimeBy(10 * 60_000L)
        assertTrue("installed during the peer pause", phone.committed.isEmpty())
        phone.liveOnScreen = true
        updater.around(onScreenWifi)
        updater.updateNow()
        runCurrent()
        assertTrue("Update now installed during the peer pause", phone.committed.isEmpty())
        assertEquals(Moment.Why.PEER_PAUSE, (updater.view.value.status as Updater.Status.Ready).why)
        assertTrue(notes.toString(), notes.any { it == "Update now: waits (peer pause)" })
    }

    @Test
    fun a_ready_update_resumes_ordinary_timing_when_the_peer_pause_ends() = runTest {
        val phone = Phone()
        val updater = readyOffScreenWaiting(phone)
        updater.around(onScreenWifi.copy(sounding = true))
        runCurrent()
        phone.peerPaused = true
        updater.around(offScreenWifi)
        advanceTimeBy(90_000)
        assertTrue("installed before the peer pause ended", phone.committed.isEmpty())

        phone.peerPaused = false
        updater.peerPauseChanged()
        advanceTimeBy(1_000)
        assertEquals("quiet time ran during the hold", 1, phone.committed.size)
    }

    @Test
    fun a_peer_hold_that_appears_during_the_copy_vetoes_the_commit() = runTest {
        val phone = Phone()
        val updater = readyOffScreenWaiting(phone)
        phone.duringCopy = { phone.peerPaused = true; phone.duringCopy = null }
        updater.around(offScreenWifi)
        advanceTimeBy(1_000)
        assertEquals(1, phone.sessions)
        assertTrue("committed over a newly armed peer pause", phone.committed.isEmpty())
        assertTrue(notes.toString(), notes.any { it.contains("peer pause (looked again before handing it to Android)") })
    }

    @Test
    fun a_pause_being_applied_covers_the_gap_before_the_hold_is_armed() = runTest {
        val phone = Phone()
        val updater = readyOffScreenWaiting(phone)
        val entered = java.util.concurrent.CountDownLatch(1)
        val finish = java.util.concurrent.CountDownLatch(1)
        val applying = Thread {
            phone.gate!!.duringPeerPause {
                entered.countDown()
                finish.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        try {
            phone.duringCopy = {
                applying.start()
                assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                phone.duringCopy = null
            }
            updater.around(offScreenWifi)
            advanceTimeBy(1_000)
            assertEquals(1, phone.sessions)
            assertTrue("committed between Pause admission and the hold being armed", phone.committed.isEmpty())
            assertTrue(notes.toString(), notes.any { it.contains("peer pause (looked again before handing it to Android)") })
        } finally {
            finish.countDown()
            applying.join(5_000)
        }
    }

    /** M1: a Play that arrives while the gate is held for the last look and commit waits for it,
     *  and a Play on its way before the last look stops the install (a cold headset Play: the
     *  player not yet past idle, the service still loading the sign-in and the queue). */
    @Test
    fun a_play_on_its_way_is_never_installed_over_and_counts_until_it_sounds_fails_or_runs_out() = runTest {
        val phone = Phone()
        val updater = readyOffScreenWaiting(phone)
        val play = phone.gate!!
        var token = -1L
        phone.duringCopy = { token = play.playAsked(); phone.duringCopy = null }
        updater.around(offScreenWifi)
        advanceTimeBy(1_000)
        assertTrue(phone.committed.isEmpty())
        assertTrue(notes.toString(), notes.any { it == "Update: not installed after all: sounding (looked again before handing it to Android)" })
        // It came to nothing (the saved queue could not be read): the moment is looked at
        // again by itself; still counted until it is settled or runs out.
        advanceTimeBy(25_000)
        assertTrue(phone.committed.isEmpty())
        play.playSettled(token)
        advanceTimeBy(Updater.BUSY_RECHECK_MS + Moment.QUIET_MS + 1_000)
        advanceUntilIdle()
        assertEquals(1, phone.committed.size)
    }

    @Test
    fun a_play_asked_for_while_the_gate_is_held_waits_for_the_commit() {
        val gate = InstallGate()
        val inside = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val committer = Thread {
            gate.commit {
                inside.countDown()
                release.await()
                order += "commit"
            }
        }.apply { start() }
        inside.await()
        val player = Thread { gate.playAsked(); order += "play" }.apply { start() }
        Thread.sleep(200)
        assertEquals("the Play waits while the gate is held", emptyList<String>(), order.toList())
        release.countDown()
        committer.join()
        player.join()
        assertEquals(listOf("commit", "play"), order.toList())
        assertTrue(gate.playWaited)
        assertTrue(gate.playPending())
    }

    @Test
    fun a_preparing_play_outlives_the_leak_guard_and_another_plays_outcome() {
        var now = 0L
        val gate = InstallGate { now }
        var leaks = 0
        gate.playLeak = { leaks++ }
        val stillPreparing = gate.playAsked()
        gate.preparingPlay(stillPreparing) { true }
        val overtaken = gate.playAsked()
        gate.playSettled(overtaken)
        val leaked = gate.playAsked()
        now += InstallGate.PLAY_HELD_MS + 1
        assertTrue(gate.playPending())
        assertEquals(1, leaks)
        gate.playSettled(leaked)
        assertTrue(gate.playPending())
        gate.playSettled(stillPreparing)
        assertFalse(gate.playPending())
    }

    /** M2: Android Auto that cannot be asked is not "not connected": the install waits and the
     *  car is asked again, at the decision and at both looks after it. */
    @Test
    fun a_car_that_cannot_be_asked_holds_the_install_and_is_asked_again() = runTest {
        val phone = Phone()
        val updater = readyOffScreenWaiting(phone)
        phone.liveCar = Car.UNKNOWN
        updater.around(offScreenWifi)
        advanceTimeBy(1_000)
        assertEquals(Moment.Why.CAR_UNKNOWN, (updater.view.value.status as Updater.Status.Ready).why)
        assertEquals(0, phone.sessions)
        val reads = phone.slowReads
        advanceTimeBy(Updater.BUSY_RECHECK_MS * 3)
        assertTrue("asked again while unknown", phone.slowReads > reads)
        assertEquals(0, phone.sessions)
        // Answers (not connected): it installs, with no other event.
        phone.liveCar = Car.NOT_CONNECTED
        advanceTimeBy(Updater.BUSY_RECHECK_MS + 1)
        advanceUntilIdle()
        assertEquals(1, phone.committed.size)
    }

    @Test
    fun a_car_provider_that_hangs_allows_a_fresh_query_with_a_worker_cap() {
        val stuck = java.util.concurrent.CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val ask = CarAsk({
            if (calls.incrementAndGet() <= CarAsk.MAX_WORKERS) stuck.await()
            Car.NOT_CONNECTED
        }, deadlineMs = 100)
        val began = System.nanoTime()
        assertEquals(Car.UNKNOWN, ask.now())
        assertTrue((System.nanoTime() - began) / 1_000_000 < 2_000)
        assertEquals("a second query has a bounded wait", Car.UNKNOWN, ask.now())
        repeat(3) { assertEquals(Car.UNKNOWN, ask.now()) }
        assertEquals(CarAsk.MAX_WORKERS, calls.get())
        stuck.countDown()
        Thread.sleep(100)
        assertEquals(Car.NOT_CONNECTED, ask.now())
        assertEquals(Car.UNKNOWN, CarAsk({ throw IllegalStateException("provider died") }).now())
    }

    /** M3: Android asking for a tap keeps the attempt: no second session meanwhile, whatever
     *  else happens; an answer for another session touches nothing. */
    @Test
    fun waiting_for_the_tap_is_still_the_attempt_no_second_session_and_foreign_answers_do_nothing() = runTest {
        val phone = Phone()
        val updater = updater(GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }, phone)
        updater.around(offScreenWifi)
        updater.start()
        advanceUntilIdle()
        val session = phone.lastSession
        updater.installAnswered(session, Updater.STATUS_PENDING_USER_ACTION, android.content.Intent())
        advanceUntilIdle()
        // Everything that could start another: Update now, the screens, the network, a check.
        updater.updateNow()
        updater.around(onScreenWifi)
        updater.around(offScreenWifi)
        updater.checkNow()
        advanceTimeBy(Updater.OVERDUE_MS * 2)
        advanceUntilIdle()
        assertEquals(1, phone.sessions)
        // A late answer for some other session: nothing.
        updater.installAnswered(session + 7, Updater.STATUS_FAILURE_ABORTED, null)
        advanceUntilIdle()
        assertEquals(Moment.Why.SESSION_HELD, updater.view.value.sessionHold)
        assertTrue(notes.contains("Update: Android's answer for session ${session + 7} is not the attempt's (attempt 0.9.1 (awaiting_confirmation, session $session)); nothing done"))
        // The person's record survives the wait (Update now's notification after success).
        assertEquals(session, UpdateStore(File(temp.root, "state.json")).kept.installing?.session)
    }

    @Test
    fun the_confirmation_is_handed_over_only_when_the_moment_and_the_channel_still_allow() = runTest {
        val phone = Phone(prerelease = true)
        val updater = updater(GitHub().apply { listed[true] = Fetched.Ok(listOf(release("0.9.1", true))) }, phone)
        updater.around(offScreenWifi)
        updater.start()
        advanceUntilIdle()
        phone.liveOnScreen = true
        val session = phone.lastSession
        val confirm = android.content.Intent()
        updater.installAnswered(session, Updater.STATUS_PENDING_USER_ACTION, confirm)
        updater.around(onScreenWifi)
        advanceUntilIdle()
        assertEquals(Updater.Question.Confirm(session), updater.questions.value)
        // Music started meanwhile, or a Play is on its way: not now.
        phone.liveSounding = true
        assertNull(updater.confirmation(session, unlocked = true))
        phone.liveSounding = false
        val play = phone.gate!!.playAsked()
        assertNull(updater.confirmation(session, unlocked = true))
        phone.gate!!.playSettled(play)
        // Stable chosen: the beta's attempt ends, its session abandoned; nothing to confirm.
        updater.choose(false)
        advanceUntilIdle()
        assertNull(updater.confirmation(session, unlocked = true))
        assertTrue(session in phone.abandoned)
        assertEquals(1, phone.sessions)
    }

    @Test
    fun declined_on_android_s_screen_it_waits_for_update_now_accepted_he_is_told_after() = runTest {
        val phone = Phone()
        val store = File(temp.root, "state.json")
        val updater = updater(GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }, phone, store)
        updater.around(offScreenWifi)
        updater.start()
        advanceUntilIdle()
        phone.liveOnScreen = true
        val first = phone.lastSession
        updater.installAnswered(first, Updater.STATUS_PENDING_USER_ACTION, android.content.Intent())
        updater.around(onScreenWifi)
        advanceUntilIdle()
        assertTrue(updater.confirmation(first, unlocked = true) != null)
        advanceUntilIdle()
        assertEquals("tapped, it is the person's install", true, UpdateStore(store).kept.installing?.byHand)
        // Declined.
        phone.held.remove(first)
        updater.installAnswered(first, Updater.STATUS_FAILURE_ABORTED, null)
        advanceUntilIdle()
        updater.around(offScreenWifi)
        advanceTimeBy(Updater.OVERDUE_MS)
        updater.around(onScreenWifi)
        advanceUntilIdle()
        assertEquals(1, phone.sessions)
        assertEquals(Moment.Why.DECLINED, (updater.view.value.status as Updater.Status.Ready).why)
        assertNull(UpdateStore(store).kept.installing)
        // Update now: a new attempt, shown again, accepted.
        updater.updateNow()
        advanceUntilIdle()
        assertEquals(2, phone.sessions)
        updater.installAnswered(phone.lastSession, Updater.STATUS_PENDING_USER_ACTION, android.content.Intent())
        advanceUntilIdle()
        assertTrue(updater.confirmation(phone.lastSession, unlocked = true) != null)
        advanceUntilIdle()
        // Android can answer the old process before the new build consumes the record.
        advanceTimeBy(Updater.OVERDUE_MS * 3)
        assertEquals(Moment.Why.SESSION_HELD, updater.view.value.sessionHold)
        phone.held.remove(phone.lastSession)
        updater.installAnswered(phone.lastSession, Updater.STATUS_SUCCESS, null)
        advanceUntilIdle()
        assertNull(updater.view.value.sessionHold)
        // (Android replaces the app; the new build starts with the record kept.)
        val kept = UpdateStore(store).kept.installing!!
        assertTrue(kept.byHand)
        val after = Phone()
        val next = afterInstall(after, kept.copy(version = "0.9.0"))
        next.around(offScreenWifi)
        next.start()
        advanceUntilIdle()
        assertEquals(listOf("0.9.0"), after.told)
    }

    @Test
    fun music_starting_while_android_s_screen_is_up_abandons_its_session() = runTest {
        val phone = Phone()
        val updater = updater(GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }, phone)
        updater.around(offScreenWifi)
        updater.start()
        advanceUntilIdle()
        phone.liveOnScreen = true
        val session = phone.lastSession
        updater.installAnswered(session, Updater.STATUS_PENDING_USER_ACTION, android.content.Intent())
        updater.around(onScreenWifi)
        advanceUntilIdle()
        assertTrue(updater.confirmation(session, unlocked = true) != null)
        updater.around(onScreenWifi.copy(sounding = true))
        advanceUntilIdle()
        assertTrue(session in phone.abandoned)
        assertTrue(notes.toString(), notes.any { it.startsWith("Update: music started while Android's confirmation was up; session $session abandoned") })
        // Not blocked: the next good moment makes a new attempt.
        phone.liveOnScreen = false
        updater.around(offScreenWifi)
        advanceTimeBy(Moment.QUIET_MS + Updater.BUSY_RECHECK_MS * 2)
        advanceUntilIdle()
        assertEquals(2, phone.sessions)
    }

    @Test
    fun a_session_android_keeps_from_before_is_waited_for_and_no_second_is_made() = runTest {
        val phone = Phone().apply { held += 55; keeps += 55 }
        val updater = updater(GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }, phone)
        updater.around(offScreenWifi)
        updater.start()
        advanceTimeBy(Updater.OVERDUE_MS / 2)
        assertEquals(0, phone.sessions)
        assertTrue(55 in phone.abandoned)
        assertEquals(Moment.Why.SESSION_HELD, updater.view.value.sessionHold)
        // Android lets go of it: the next look installs.
        phone.keeps.clear()
        phone.held.clear()
        advanceTimeBy(Updater.OVERDUE_MS * 2)
        advanceUntilIdle()
        assertEquals(1, phone.sessions)
    }

    @Test
    fun at_start_sessions_left_by_a_killed_process_are_abandoned() = runTest {
        val phone = Phone().apply { held += listOf(41, 42) }
        val updater = updater(GitHub(), phone)
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertEquals(listOf(41, 42), phone.abandoned)
        assertTrue(phone.held.isEmpty())
    }

    @Test
    fun committed_with_no_answer_is_put_to_android_s_list_and_a_session_gone_ends_the_attempt() = runTest {
        val phone = Phone()
        val updater = updater(GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }, phone)
        updater.around(offScreenWifi)
        updater.start()
        advanceTimeBy(1_000)
        assertEquals(1, phone.sessions)
        // Android lost it, and never said.
        phone.held.clear()
        advanceTimeBy(Updater.OVERDUE_MS + 2_000)
        assertTrue(notes.toString(), notes.any { it.startsWith("Update: Android gave no answer for session") })
        advanceUntilIdle()
        assertTrue(notes.toString(), notes.any { it.startsWith("Update: Android gave no answer for session") })
        assertEquals("the decision is taken again", 2, phone.sessions)
    }

    /** M4: the attempt is for one file. A check begun while the update was ready answers,
     *  with another file for the same version, while the old file is being copied into
     *  Android's session: the old bytes are never committed (the last look, under the gate,
     *  sees the attempt ended), the new file is fetched, checked and installed. Real threads:
     *  the updater's own and the installer's, as on a phone. */
    @Test
    fun another_file_for_the_same_version_mid_copy_is_never_installed_as_the_old() = kotlinx.coroutines.runBlocking {
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        val confined = pool.asCoroutineDispatcher()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + confined)
        var now = 1_700_000_000_000L
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val phone = Phone().apply { modelSessions = true }
        val gate = InstallGate().also { phone.gate = it }
        val said = java.util.Collections.synchronizedList(mutableListOf<String>())
        val updater = Updater(
            rules = Answers(), offers = CoreOffers().also { made += it }, source = github, store = UpdateStore(File(temp.root, "state.json")),
            folder = File(temp.root, "update"), app = phone, scope = scope, clock = { now }, note = { said += it },
            io = kotlinx.coroutines.Dispatchers.IO, confined = confined, gate = gate, display = confined,
        )
        fun until(what: String, done: () -> Boolean) {
            val limit = System.nanoTime() + 20_000_000_000L
            while (!done()) {
                check(System.nanoTime() < limit) { "$what: not within 20 s; $said" }
                Thread.sleep(10)
            }
        }
        try {
            updater.around(onScreenWifi)
            updater.start()
            until("ready") { updater.view.value.status is Updater.Status.Ready }
            val corrected = "a corrected build".toByteArray()
            github.bytes = corrected
            github.listed[false] = Fetched.Ok(listOf(release("0.9.1", false, digest = "sha256:" + sha256(corrected)).let { it.copy(assets = it.assets.map { a -> a.copy(size = corrected.size.toLong()) }) }))
            val answer = CompletableDeferred<Unit>()
            github.hold = answer
            // The six-hourly check goes out while it is ready, and is slow to answer...
            now += Updater.RECHECK_MS
            updater.inFront()
            until("the check out") { github.checks.size == 2 }
            // ...and answers while the old file is being copied into the session.
            phone.duringCopy = {
                answer.complete(Unit)
                until("the attempt ended") { said.any { it.startsWith("Update: the attempt for 0.9.1 ended") } }
            }
            updater.around(offScreenWifi)
            until("the new file installed") { phone.committedSha.isNotEmpty() }
            assertEquals("the old file's session was made, and not committed", 2, phone.sessions)
            assertEquals("the new file waited for the old open session to finish", 1, phone.mostHeld)
            assertEquals("only the new file is handed to Android", listOf(sha256(corrected)), phone.committedSha.toList())
            assertEquals(2, github.downloads)
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            pool.shutdownNow()
        }
    }

    /** A veto never strands an update: a write that began during the copy, and ends with
     *  nothing else happening, is followed by an install. */
    @Test
    fun a_vetoed_attempt_is_decided_again_by_itself() = runTest {
        val phone = Phone()
        val updater = readyOffScreenWaiting(phone)
        phone.duringCopy = { phone.writingNow = true }
        updater.around(offScreenWifi)
        advanceTimeBy(1_000)
        assertTrue(phone.committed.isEmpty())
        phone.duringCopy = null
        phone.writingNow = false
        advanceTimeBy(Updater.BUSY_RECHECK_MS * 3)
        advanceUntilIdle()
        assertEquals(1, phone.committed.size)
    }

    @Test
    fun attempt_model_a_failed_list_never_permits_a_second_session() = runTest {
        val phone = Phone().apply { modelSessions = true; held += 17; keeps += 17; listingFails = true }
        val updater = updater(GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }, phone, scope = backgroundScope)
        updater.around(offScreenWifi)
        updater.start()
        advanceTimeBy(1_000)
        assertEquals("P1: unknown is not an empty Android session list", 0, phone.sessions)
        assertTrue("P4: the wait has a reason", (updater.view.value.status as? Updater.Status.Ready)?.why != null)
        phone.listingFails = false
        phone.held.clear()
        advanceTimeBy(Updater.OVERDUE_MS * 2)
        assertEquals("P3: installation can resume", 1, phone.sessions)
        assertEquals("P2: the authorised digest", listOf(sha), phone.committedSha.toList())
    }

    @Test
    fun attempt_model_a_commit_handoff_owns_the_session_before_io_returns() = runTest {
        val phone = Phone(prerelease = true).apply { modelSessions = true }
        val github = GitHub().apply { listed[true] = Fetched.Ok(listOf(release("0.9.1", true))) }
        val updater = updater(github, phone, scope = backgroundScope)
        phone.afterCommit = { updater.choose(false) }
        updater.around(offScreenWifi)
        updater.start()
        advanceTimeBy(1_000)
        assertEquals("P2: the authorised digest at handoff", listOf(sha), phone.committedSha.toList())
        advanceTimeBy(Updater.BUSY_RECHECK_MS + 1)
        assertEquals("the attempt must know that Android accepted before processing the withdrawal", listOf(phone.lastSession), phone.abandoned)
        assertTrue(phone.held.isEmpty())
    }

    @Test
    fun attempt_model_lost_result_recovers_even_after_the_last_poll() = runTest {
        val phone = Phone().apply { modelSessions = true }
        val updater = updater(GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }, phone, scope = backgroundScope)
        updater.around(offScreenWifi)
        updater.start()
        advanceTimeBy(1_000)
        assertEquals(listOf(sha), phone.committedSha.toList())
        phone.keeps += phone.lastSession
        advanceTimeBy(Updater.OVERDUE_MS * 5)
        assertEquals("P1: Android still holds this session", 1, phone.mostHeld)
        assertEquals("P4: a retained session explains its hold", Moment.Why.SESSION_HELD, updater.view.value.sessionHold)
        phone.liveOnScreen = true
        updater.around(onScreenWifi)
        advanceTimeBy(1_000)
        // Android loses the callback and later deletes the session on its own.
        phone.held.clear()
        advanceTimeBy(Updater.OVERDUE_MS * 3)
        assertTrue("P3: the lost result cannot leave Installing forever: ${updater.view.value}", updater.view.value.status is Updater.Status.Ready)
    }

    @Test
    fun attempt_model_seeded_restarts_and_delayed_abandons() = runTest {
        for (seed in 0 until 64) {
            val random = kotlin.random.Random(seed)
            val phone = Phone().apply { modelSessions = true }
            val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
            val root = temp.newFolder()
            val store = File(root, "state.json")
            val folder = File(root, "update")
            var process = kotlinx.coroutines.Job(backgroundScope.coroutineContext[kotlinx.coroutines.Job])
            fun start(): Updater = updater(github, phone, store, folder, kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + process)).also {
                phone.liveOnScreen = false
                it.around(offScreenWifi)
                it.start()
            }
            var updater = start()
            advanceTimeBy(1_000)
            repeat(random.nextInt(4, 20)) {
                when (random.nextInt(7)) {
                    0 -> phone.listingFails = !phone.listingFails
                    1 -> phone.keeps += phone.held
                    2 -> phone.held.firstOrNull()?.let { id -> phone.held.remove(id) }
                    3 -> updater.checkNow()
                    4 -> updater.updateNow()
                    5 -> {
                        process.cancel()
                        advanceTimeBy(1)
                        process = kotlinx.coroutines.Job(backgroundScope.coroutineContext[kotlinx.coroutines.Job])
                        updater = start()
                    }
                    6 -> updater.inFront()
                }
                advanceTimeBy(random.nextLong(1_000, 110_000))
            }
            assertTrue("P1 seed $seed: ${phone.mostHeld} sessions", phone.mostHeld <= 1)
            assertTrue("P2 seed $seed: ${phone.committedSha}", phone.committedSha.all { it == sha })
            phone.listingFails = false
            phone.liveOnScreen = true
            updater.around(onScreenWifi)
            advanceTimeBy(1_000)
            val faultedSession = phone.lastSession
            phone.keeps.clear()
            phone.held.clear()
            advanceTimeBy(Updater.OVERDUE_MS * 6)
            // A manual request queued behind the retained session can start a fresh attempt.
            // Once faults stop, Android answers for that fresh session instead of losing it too.
            val fresh = phone.lastSession > faultedSession && phone.held.singleOrNull() == phone.lastSession
            if (fresh) {
                phone.held.clear()
                updater.installAnswered(phone.lastSession, Updater.STATUS_SUCCESS, null)
                advanceTimeBy(1_000)
            }
            val status = updater.view.value.status
            assertTrue("P3 seed $seed, faulted $faultedSession, latest ${phone.lastSession}: ${updater.view.value}",
                status is Updater.Status.Ready || fresh && status is Updater.Status.Idle)
            assertNull("P4 seed $seed: previous session hold released", updater.view.value.sessionHold)
            process.cancel()
        }
    }

    @Test
    fun attempt_model_restart_between_session_creation_and_record() = runTest {
        val phone = Phone().apply { modelSessions = true }
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val store = File(temp.root, "state.json")
        val process = kotlinx.coroutines.Job(backgroundScope.coroutineContext[kotlinx.coroutines.Job])
        val killed = updater(github, phone, store = store, scope = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + process))
        phone.beforeRecord = {
            phone.keeps += phone.lastSession
            process.cancel()
            throw kotlinx.coroutines.CancellationException("simulated process death before writing the record")
        }
        killed.around(offScreenWifi)
        killed.start()
        advanceTimeBy(1_000)
        assertTrue(UpdateStore(store).kept.installing == null)
        val orphan = phone.held.single()
        phone.beforeRecord = null
        val restarted = updater(github, phone, store = store, scope = backgroundScope)
        restarted.around(offScreenWifi)
        restarted.start()
        advanceTimeBy(1_000)
        assertEquals("P4: retained orphan has a reason", Moment.Why.SESSION_HELD, restarted.view.value.sessionHold)
        assertEquals("P1: no second session", listOf(orphan), phone.held)
        assertTrue(orphan in phone.abandoned)
        phone.held.clear()
        advanceTimeBy(Updater.OVERDUE_MS * 2)
        assertEquals("P2/P3: the next session commits the authorised file", listOf(sha), phone.committedSha.toList())
        assertEquals(1, phone.mostHeld)
    }

    @Test
    fun attempt_model_restart_with_record_during_copy_after_commit_and_at_confirmation() = runTest {
        for (phase in listOf("copying", "committed", "confirmation")) {
            val phone = Phone().apply { modelSessions = true }
            val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
            val root = temp.newFolder()
            val store = File(root, "state.json")
            val folder = File(root, "update")
            val process = kotlinx.coroutines.Job(backgroundScope.coroutineContext[kotlinx.coroutines.Job])
            fun die() {
                phone.keeps += phone.lastSession
                process.cancel()
            }
            if (phase == "copying") phone.duringCopy = {
                die()
                throw kotlinx.coroutines.CancellationException("process died during copy")
            }
            if (phase == "committed") phone.afterCommit = ::die
            val previous = updater(github, phone, store, folder, kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + process))
            previous.around(offScreenWifi)
            previous.start()
            advanceTimeBy(1_000)
            val orphan = phone.held.single()
            if (phase == "confirmation") {
                previous.installAnswered(orphan, Updater.STATUS_PENDING_USER_ACTION, android.content.Intent())
                advanceTimeBy(1_000)
                die()
            }
            assertEquals(phase, orphan, UpdateStore(store).kept.installing?.session)
            assertEquals(phase, sha, UpdateStore(store).kept.installing?.sha256)
            phone.duringCopy = null
            phone.afterCommit = null
            phone.liveOnScreen = true
            val next = updater(github, phone, store, folder, backgroundScope)
            next.around(onScreenWifi)
            next.start()
            advanceTimeBy(1_000)
            assertEquals("P4 $phase", Moment.Why.SESSION_HELD, next.view.value.sessionHold)
            assertEquals("P1 $phase", listOf(orphan), phone.held.toList())
            phone.held.clear()
            advanceTimeBy(Updater.OVERDUE_MS * 2)
            assertTrue("P3 $phase: ${next.view.value}", next.view.value.status is Updater.Status.Ready)
            assertNull(UpdateStore(store).kept.installing)
            next.updateNow()
            advanceTimeBy(1_000)
            assertEquals("P2 $phase", sha, phone.committedSha.last())
            assertEquals("P1 $phase", 1, phone.mostHeld)
        }
    }

    @Test
    fun manual_update_waits_for_a_known_car_but_accepts_an_unknown_read() = runTest {
        val phone = Phone().apply { liveOnScreen = true }
        val updater = readyOffScreenWaiting(phone)
        phone.liveCar = Car.CONNECTED
        updater.updateNow()
        advanceTimeBy(1_000)
        assertEquals(Moment.Why.IN_CAR, updater.view.value.heldBy)
        assertTrue(phone.committed.isEmpty())
        phone.liveCar = Car.UNKNOWN
        updater.updateNow()
        advanceTimeBy(1_000)
        assertEquals(listOf(sha), phone.committedSha.toList())
    }

    @Test
    fun round_five_car_controller_vetoes_commit_even_with_an_unreadable_provider() = runTest {
        val phone = Phone().apply { liveOnScreen = true; liveCar = Car.UNKNOWN }
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val updater = updater(github, phone, scope = backgroundScope)
        updater.around(onScreenWifi)
        updater.start()
        advanceTimeBy(1_000)
        val controller = Any()
        try {
            phone.duringCopy = { CarControllers.connected(controller) }
            updater.updateNow()
            advanceTimeBy(1_000)
            assertEquals(1, phone.sessions)
            assertTrue("a connected car vetoes the handoff", phone.committed.isEmpty())
            assertEquals(Moment.Why.IN_CAR, (updater.view.value.status as Updater.Status.Ready).why)
            advanceTimeBy(Updater.BUSY_RECHECK_MS)
            assertEquals("About keeps the car reason while the controller is here",
                Moment.Why.IN_CAR, (updater.view.value.status as Updater.Status.Ready).why)

            phone.duringCopy = null
            CarControllers.disconnected(controller)
            updater.updateNow()
            advanceTimeBy(1_000)
            assertEquals(listOf(sha), phone.committedSha.toList())
        } finally {
            CarControllers.serviceEnded()
        }
    }

    @Test
    fun round_five_ending_abandons_the_known_confirmation_even_if_listing_fails() = runTest {
        val phone = Phone()
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
        val updater = updater(github, phone, scope = backgroundScope)
        updater.around(offScreenWifi)
        updater.start()
        advanceTimeBy(1_000)
        val session = phone.lastSession
        updater.installAnswered(session, Updater.STATUS_PENDING_USER_ACTION, android.content.Intent())
        phone.liveOnScreen = true
        updater.around(onScreenWifi)
        advanceTimeBy(1_000)
        assertTrue(updater.launchConfirmation(session, { true }) {})

        phone.listingFails = true
        updater.around(onScreenWifi.copy(startingPlayback = true))
        advanceTimeBy(1_000)
        assertEquals(listOf(session), phone.abandoned)
        assertEquals(Moment.Why.SESSIONS_UNKNOWN, updater.view.value.sessionHold)
        assertEquals("admission still waits for a successful list", 1, phone.sessions)

        phone.listingFails = false
        updater.around(onScreenWifi)
        updater.inFront()
        advanceTimeBy(1_000)
        assertNull(updater.view.value.sessionHold)
    }

    @Test
    fun round_five_slow_installer_call_only_shows_a_message_until_it_returns() = runTest {
        val phone = Phone()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        phone.beforeListing = {
            entered.countDown()
            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
        }
        val github = GitHub()
        val updater = updater(github, phone, scope = backgroundScope, io = kotlinx.coroutines.Dispatchers.IO)
        updater.start()
        testScheduler.runCurrent()
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            advanceTimeBy(59_999)
            assertFalse(updater.installerUnanswered.value)
            advanceTimeBy(2)
            assertTrue("About has words for the call that has not answered", updater.installerUnanswered.value)
            assertTrue(github.checks.isEmpty())
            assertEquals(0, phone.sessions)
        } finally {
            release.countDown()
        }
        val deadline = System.nanoTime() + 5_000_000_000L
        while ((updater.installerUnanswered.value || github.checks.isEmpty()) && System.nanoTime() < deadline) {
            testScheduler.runCurrent()
            Thread.sleep(5)
        }
        assertFalse(updater.installerUnanswered.value)
        assertEquals(listOf(false), github.checks)
    }

    @Test
    fun the_live_car_collector_vetoes_a_negative_provider_sample_at_commit() = runTest {
        val phone = Phone().apply { liveOnScreen = true }
        val updater = readyOffScreenWaiting(phone)
        phone.duringCopy = { phone.collectorCar = true }
        updater.updateNow()
        advanceTimeBy(1_000)
        assertEquals(1, phone.sessions)
        assertTrue(phone.committed.isEmpty())
        assertTrue(notes.toString(), notes.any { it == "Update: not installed after all: in car (looked again before handing it to Android)" })
        phone.collectorCar = false
        advanceUntilIdle()
    }

    @Test
    fun refused_confirmation_launch_can_be_requested_again_and_pending_play_revokes_it() = runTest {
        val phone = Phone()
        val updater = updater(GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }, phone)
        updater.around(offScreenWifi)
        updater.start()
        advanceUntilIdle()
        val session = phone.lastSession
        updater.installAnswered(session, Updater.STATUS_PENDING_USER_ACTION, android.content.Intent())
        phone.liveOnScreen = true
        updater.around(onScreenWifi)
        advanceUntilIdle()
        assertFalse(updater.launchConfirmation(session, { true }) { throw SecurityException("simulated launch denial") })
        advanceTimeBy(Updater.BUSY_RECHECK_MS + 1)
        assertEquals(Updater.Question.Confirm(session), updater.questions.value)
        assertTrue(updater.launchConfirmation(session, { true }) {})
        phone.liveCar = Car.UNKNOWN
        phone.downloadingSongs = true
        phone.writingNow = true
        updater.around(onScreenWifi)
        advanceTimeBy(1_000)
        assertTrue("Unknown, downloads and writes leave an open confirmation alone", phone.abandoned.isEmpty())
        updater.around(onScreenWifi.copy(startingPlayback = true))
        advanceTimeBy(1_000)
        assertTrue(session in phone.abandoned)
        assertEquals(1, phone.sessions)
        assertEquals(null, updater.questions.value)
        phone.liveCar = Car.NOT_CONNECTED
        phone.downloadingSongs = false
        phone.writingNow = false
        updater.around(onScreenWifi)
        advanceUntilIdle()
    }

    @Test
    fun attempt_model_an_early_result_arrives_when_the_updater_attaches() {
        val inbox = InstallReplyInbox()
        val results = mutableListOf<Pair<Int, Int>>()
        inbox.receive(17, Updater.STATUS_PENDING_USER_ACTION, null)
        inbox.receive(17, Updater.STATUS_FAILURE_ABORTED, null)
        assertTrue(results.isEmpty())
        inbox.attach { session, status, _ -> results += session to status }
        inbox.receive(18, Updater.STATUS_SUCCESS, null)
        assertEquals(listOf(17 to Updater.STATUS_PENDING_USER_ACTION, 17 to Updater.STATUS_FAILURE_ABORTED, 18 to Updater.STATUS_SUCCESS), results)
    }

    private fun Updater.confirmation(session: Int, unlocked: Boolean): android.content.Intent? {
        var shown: android.content.Intent? = null
        launchConfirmation(session, { unlocked }) { shown = it }
        return shown
    }

    private fun TestScope.afterInstall(phone: Phone, installing: UpdateStore.Installing): Updater {
        val store = File(temp.newFolder(), "state.json")
        UpdateStore(store).change { it.copy(installing = installing) }
        return updater(GitHub(), phone, store)
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
