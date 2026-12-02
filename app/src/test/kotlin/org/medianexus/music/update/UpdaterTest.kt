package org.medianexus.music.update

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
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
        /** Live facts: null is "as last reported". */
        var liveSounding: Boolean? = null
        var liveCar: Boolean? = null
        var liveOnScreen: Boolean? = null
        /** Runs inside the check of the file, and inside the copy into the session. */
        var duringCheck: (() -> Unit)? = null
        var duringCopy: (() -> Unit)? = null
        /** The bytes the copy into the session saw, if not the file's. */
        var copiedSha: String? = null
        var sessions = 0
        override fun installedCode() = 9000L
        override fun signers() = ours
        override fun read(file: File) = read.also { duringCheck?.invoke() }
        override fun mayInstall() = may
        override fun live() = Updater.Live(liveSounding, liveCar, downloadingSongs, writingNow, liveOnScreen)
        override fun commit(file: File, sha256: String, lastLook: () -> String?): Updater.Committed {
            sessions++
            duringCopy?.invoke()
            if ((copiedSha ?: sha256(file.readBytes())) != sha256) return Updater.Committed.NOT_THE_BYTES
            if (lastLook() != null) return Updater.Committed.NOT_NOW
            committed += file.name
            return Updater.Committed.COMMITTED
        }
        override fun abandonLeftOver() = Unit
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

    private fun TestScope.updater(github: GitHub, phone: Phone, store: File = File(temp.root, "state.json"), folder: File = File(temp.root, "update")): Updater {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val offers = CoreOffers().also { made += it }
        return Updater(
            rules = Answers(), offers = offers, source = github, store = UpdateStore(store), folder = folder, app = phone,
            scope = this, clock = { testScheduler.currentTime + 1_700_000_000_000 }, elapsed = { testScheduler.currentTime * 1_000_000 },
            // (The check and the copy on a dispatcher of their own, as on the phone: whatever is
            // asked of the updater meanwhile runs between, as the review of P41 asked.)
            note = { notes += it }, io = StandardTestDispatcher(testScheduler), confined = dispatcher,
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
            "a Play pressed, the player not yet past idle" to { it.liveSounding = true },
            "the car connected" to { it.liveCar = true },
            "a song download began" to { it.downloadingSongs = true },
            "a write began" to { it.writingNow = true },
            "the app came on screen" to { it.liveOnScreen = true },
        )
        for ((what, change) in changes) {
            notes.clear()
            val root = temp.newFolder()
            val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("0.9.1", false))) }
            val phone = Phone()
            val updater = updater(github, phone, File(root, "state.json"), File(root, "update"))
            updater.around(onScreenWifi)
            updater.start()
            advanceUntilIdle()
            // Ready; the app leaves the screen: the install begins, and the check runs...
            phone.duringCheck = { change(phone) }
            updater.around(offScreenWifi)
            advanceUntilIdle()
            assertTrue(what, phone.committed.isEmpty())
            assertEquals(what, 0, phone.sessions)
            assertTrue(what + notes, notes.any { it.startsWith("Update: not installed after all:") })
            assertTrue(what, updater.view.value.status is Updater.Status.Ready)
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
        phone.duringCopy = { phone.liveCar = true }
        updater.around(offScreenWifi)
        advanceUntilIdle()
        assertEquals(1, phone.sessions)
        assertTrue(phone.committed.isEmpty())
        assertTrue(notes.toString(), notes.any { it.startsWith("Update: not installed after all: in car") && it.endsWith("(looked again before handing it to Android)") })
        assertTrue(updater.view.value.status is Updater.Status.Ready)
        // The car gone, the next moment installs.
        phone.duringCopy = null
        phone.liveCar = false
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
        updater.installAnswered(Updater.STATUS_FAILURE_ABORTED, null)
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
        assertTrue(notes.contains("Update: 0.9.1 refused: larger than any build could be (over 200 MB); the file was deleted"))
    }

    @Test
    fun a_version_whose_code_android_cannot_hold_is_never_offered() = runTest {
        val github = GitHub().apply { listed[false] = Fetched.Ok(listOf(release("2200.0.0", false))) }
        val updater = updater(github, Phone())
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
        assertEquals(0, github.downloads)
        assertTrue(notes.contains("Update: 2200.0.0 passed over: no version code Android can hold"))
    }

    /** GitHub's rate limit (the lead's rule, 2 Dec): not asked again before the time it gave,
     *  by itself or by "Check for updates"; not a failure to retry. */
    @Test
    fun github_s_rate_limit_is_waited_out_and_check_for_updates_answers_without_asking() = runTest {
        val until = testScheduler.currentTime + 1_700_000_000_000 + 600_000
        val github = GitHub().apply { listed[false] = Fetched.Failed(Failure.RATE_LIMITED, 403, until = until) }
        val updater = updater(github, Phone())
        updater.around(onScreenWifi)
        updater.start()
        advanceUntilIdle()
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
        // After it, the next occasion asks.
        github.listed[false] = Fetched.Ok(listOf(release("0.9.1", false)))
        advanceTimeBy(6 * 60_000)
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
        assertEquals(emptyList<String>(), folder.list().orEmpty().toList())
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
        updater.installAnswered(Updater.STATUS_PENDING_USER_ACTION, confirm)
        advanceUntilIdle()
        assertNull("nothing is shown over another app or the lock screen", updater.questions.value)
        updater.around(onScreenWifi)
        advanceUntilIdle()
        assertEquals(Updater.Question.Confirm(confirm), updater.questions.value)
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

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
