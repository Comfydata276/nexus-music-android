package org.medianexus.music.nexus

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.Graph
import org.medianexus.music.SessionState
import org.medianexus.music.core.Core
import org.medianexus.music.core.CoreException
import org.medianexus.music.core.CoreHttp
import org.medianexus.music.core.Outcome
import org.medianexus.music.core.StandIn
import org.medianexus.music.graph
import org.medianexus.music.net.ApiError
import org.medianexus.music.net.await
import org.medianexus.music.requests.RequestsNow
import org.medianexus.music.requests.RequestsRoute
import org.medianexus.music.requests.RequestsSettings
import org.medianexus.music.requests.RequestsSecrets
import org.medianexus.music.requests.ServerBatch
import org.medianexus.music.store.SecretBox
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * **Signing in, through the Nexus server's machine, end to end** (the backend design's 8.5, 6.4,
 * section 11): the app's own driver of the shared core's `nexus::client`, over HTTPS to a
 * stand-in backend whose every answer the core's own encoder wrote, the music server at the
 * address it hands back. What is kept afterwards; what is never kept; a refusal; and **the
 * local-network permission judged after a failure in which no connection was opened, both ways
 * round**: the address leads inside and the permission is not held (the machine says to ask), and
 * it does not (it says the server can't be reached, and nothing of the permission).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class SignInTest {
    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()

        const val PASSWORD = "a password long enough"
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)

    @Before
    fun start() {
        standIn.start()
        runBlocking { app.graph.session.restored() }
    }

    @After
    fun stop() {
        Nexus.socketsForTests = null
        runCatching { app.graph.nexus?.stop() }
        standIn.stop()
    }

    private fun nexus(graph: Graph = app.graph): Nexus = runBlocking {
        graph.started()
        withTimeout(30_000) {
            while (graph.nexus?.started != true) kotlinx.coroutines.delay(10)
            graph.nexus!!
        }
    }

    private fun press(nexus: Nexus, address: String = standIn.address) = nexus.press(buildJsonObject {
        put("sign_in", buildJsonObject { put("address", address); put("email", "tester@example.org"); put("password", PASSWORD) })
    })

    private fun shown(nexus: Nexus, what: (NexusShown) -> Boolean): NexusShown = runBlocking { withTimeout(30_000) { nexus.shown.first { it != null && what(it) }!! } }

    @Test
    fun signingInKeepsTheSessionAndTheMusicLoginAndNeverThePassword() {
        plainGraph()
        standIn.signIn(app)
        val now = app.graph.session.state.value as SessionState.SignedIn
        // The client for the music server is made from the salt and token handed over.
        assertEquals(64, now.api.login.now.salt.length)
        assertEquals("1", now.api.login.now.count)
        // Kept, as one thing: the session, the music login, the account; never the password.
        val parts = app.graph.nexusKept.load()!!
        assertTrue(parts.session)
        assertEquals("tester", parts.music?.name)
        assertEquals("7", parts.account?.account)
        val onDisk = Graph.signInFile(app).readBytes().toString(Charsets.UTF_8)
        assertFalse("the password typed was kept", PASSWORD in onDisk)
        for (file in app.filesDir.walkTopDown().filter { it.isFile } + app.noBackupFilesDir.walkTopDown().filter { it.isFile }) {
            assertFalse("the password typed is in ${file.name}", PASSWORD in file.readBytes().toString(Charsets.ISO_8859_1))
        }
        // Asked: hello, then the sign-in, to the address typed, and nothing else of it.
        assertEquals(listOf("/nexus/api/hello", "/nexus/api/signin"), standIn.backendAnswered.toList().take(2))
        // And the folder is who the person is to the backend.
        assertEquals(Folders.personOf(KeptAccount(standIn.address, BackendStandIn.BACKEND_ID, "7")), now.account.key)
    }

    @Test
    fun aDefiniteOpenFailureRemovesTheOldFileAndAllowsSignIn() {
        val sealed = byteArrayOf(1, 2, 3)
        val graph = plainGraph { if (it.contentEquals(sealed)) null else it }
        val file = Graph.signInFile(app).apply { writeBytes(sealed) }
        val driver = nexus(graph)
        shown(driver) { it.screen == "sign_in" && it.signIn.state == "idle" }
        assertFalse(file.exists())
        standIn.signIn(app)
        assertTrue(graph.nexusKept.load()!!.session)
    }

    @Test
    fun aPassingOpenFailureKeepsTheFileUntilAFreshSignInSucceeds() {
        val sealed = byteArrayOf(1, 2, 3)
        val graph = plainGraph {
            if (it.contentEquals(sealed)) throw java.security.ProviderException("test keystore failure")
            it
        }
        val file = Graph.signInFile(app).apply { writeBytes(sealed) }
        val driver = nexus(graph)
        shown(driver) { it.screen == "sign_in" && it.signIn.state == "not_opened" }
        assertTrue(file.readBytes().contentEquals(sealed))
        standIn.signIn(app)
        assertFalse(file.readBytes().contentEquals(sealed))
        assertTrue(graph.nexusKept.load()!!.session)
    }

    @Test
    fun aWrongPasswordIsSaidAndNobodyIsSignedIn() {
        standIn.backendThere = true
        standIn.refuseSignIn = true
        val nexus = nexus(plainGraph())
        press(nexus)
        val said = shown(nexus) { it.signIn.state == "wrong_login" }
        assertTrue("the machine's words for it", said.signIn.words.isNotEmpty())
        assertTrue(said.signIn.isError)
        assertEquals(SessionState.SignedOut, app.graph.session.state.value)
        assertFalse(app.graph.nexusKept.load()!!.session)
    }

    @Test
    fun aSlowSignInKeepsOneFlightAndShowsNeutralWorking() {
        val graph = plainGraph()
        standIn.backendThere = true
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/hello") {
                arrived.countDown()
                check(release.await(8, TimeUnit.SECONDS))
            }
            standIn.there(request)
        }
        val driver = nexus(graph)
        press(driver)
        try {
            assertTrue(arrived.await(8, TimeUnit.SECONDS))
            val working = shown(driver) { it.signIn.state == "working" }
            assertFalse(working.signIn.isError)
            assertEquals("", working.signIn.words)
            press(driver)
            driver.workers.first().submit {}.get(3, TimeUnit.SECONDS)
            assertEquals(1, standIn.asked.count { it == "GET /nexus/api/hello" })
        } finally {
            release.countDown()
        }
        shown(driver) { it.screen == "signed_in" }
        assertEquals(1, standIn.asked.count { it == "POST /nexus/api/signin" })
    }

    @Test
    fun signingOutWhileOfflineSendsOnlyTheSignOut() {
        val saving = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pause = java.util.concurrent.atomic.AtomicBoolean()
        val graph = plainGraph(beforeSeal = {
            if (pause.compareAndSet(true, false)) {
                saving.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        })
        standIn.signIn(app)
        val driver = graph.nexus!!
        val account = until { graph.accounts.state.value }
        until { Unit.takeIf { "GET /rest/getStarred2" in standIn.asked } }
        graph.settings.update { it.copy(offline = true) }
        until { driver.appSession.value?.takeIf { it.offline } }
        runBlocking {
            account.submit(org.medianexus.music.store.Pending.Star("song", "s1", true))
            account.submit(org.medianexus.music.store.Pending.Rating("s2", 4))
            account.submit(org.medianexus.music.store.Pending.Played("s3", 1234))
        }
        // Finish sign-in's already-emitted bootstrap reads before taking the wire baseline.
        // The next test deliberately leaves work active and queued at the tap.
        val dispatcher = graph.http.dispatcher
        until { Unit.takeIf { dispatcher.runningCallsCount() == 0 && dispatcher.queuedCallsCount() == 0 } }
        standIn.backendThere = true
        val before = standIn.asked.size
        pause.set(true)
        driver.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        try {
            assertTrue(saving.await(5, TimeUnit.SECONDS))
            assertTrue("Offline still holds while the outgoing session is on the phone", graph.settings.value.offline)
            assertEquals(emptyList<String>(), standIn.asked.drop(before))
        } finally {
            release.countDown()
        }
        shown(driver) { it.screen == "sign_in" }
        until { Unit.takeIf { graph.session.state.value == SessionState.SignedOut && !graph.settings.value.offline } }
        until { Unit.takeIf { "/nexus/api/signout" in standIn.backendAnswered } }
        assertNull(graph.accounts.state.value)
        assertTrue(account.api.login.isRefused)
        assertEquals(listOf("POST /nexus/api/signout"), standIn.asked.drop(before))
        assertFalse(graph.nexusKept.load()!!.session)
    }

    @Test
    fun signOutTapCancelsActiveMusicAndFencesQueuedRequestsBeforeAccountForget() {
        val graph = plainGraph()
        standIn.signIn(app)
        val driver = graph.nexus!!
        val account = until { graph.accounts.state.value }
        val holdingMusic = CountDownLatch(1)
        val releaseMusic = CountDownLatch(1)
        val holdingWorker = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        val dispatcher = graph.http.dispatcher
        val holderPath = "/nexus/test-hold"
        standIn.answer = { request ->
            if (request.url.encodedPath == holderPath) {
                holdingMusic.countDown()
                check(releaseMusic.await(15, TimeUnit.SECONDS))
                MockResponse.Builder().code(204).build()
            } else {
                standIn.there(request)
            }
        }
        try {
            runBlocking {
                // Fill the only HTTP slot so these calls pass the API's Offline check but
                // cannot reach the send gate until after sign-out is tapped.
                dispatcher.maxRequests = 1
                val url = account.api.coverUrl("fixture", 1).toHttpUrl().newBuilder().encodedPath(holderPath).build()
                val holderCall = graph.http.newCall(Request.Builder().url(url).build())
                val holder = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { holderCall.await().close() }
                }
                assertTrue(holdingMusic.await(10, TimeUnit.SECONDS))
                driver.workers.first().submit {
                    holdingWorker.countDown()
                    check(releaseWorker.await(15, TimeUnit.SECONDS))
                }
                assertTrue(holdingWorker.await(5, TimeUnit.SECONDS))
                val playlists = async(start = CoroutineStart.UNDISPATCHED) { runCatching { account.api.playlistsStated() } }
                val scan = async(start = CoroutineStart.UNDISPATCHED) { runCatching { account.api.scanStatus() } }
                val ping = async(start = CoroutineStart.UNDISPATCHED) { runCatching { account.api.ping() } }
                val endpoints = setOf("/rest/getPlaylists", "/rest/getScanStatus", "/rest/ping")
                assertTrue(dispatcher.queuedCalls().map { it.request().url.encodedPath }.containsAll(endpoints))
                val before = standIn.asked.size
                driver.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
                releaseMusic.countDown()
                withTimeout(10_000) {
                    val activeError = holder.await().exceptionOrNull()
                    val errors = listOf(playlists.await(), scan.await(), ping.await()).map { it.exceptionOrNull() }
                    assertEquals(emptyList<String>(), standIn.asked.drop(before))
                    assertTrue(holderCall.isCanceled())
                    assertTrue(activeError is java.io.IOException)
                    assertTrue(errors.all { it is ApiError.Server && it.code == 40L })
                    assertTrue(graph.session.state.value is SessionState.SignedIn)
                }
                releaseWorker.countDown()
                shown(driver) { it.screen == "sign_in" }
                until { Unit.takeIf { "/nexus/api/signout" in standIn.backendAnswered } }
                assertEquals(listOf("POST /nexus/api/signout"), standIn.asked.drop(before))
            }
        } finally {
            releaseMusic.countDown()
            releaseWorker.countDown()
        }
    }

    @Test
    fun signingOutAgainKeepsTheSignedOutOfflineSetting() {
        val graph = plainGraph()
        graph.settings.update { it.copy(offline = true) }
        val driver = nexus(graph)
        shown(driver) { it.screen == "sign_in" }
        driver.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        driver.workers.first().submit {}.get(3, TimeUnit.SECONDS)
        assertTrue(graph.settings.value.offline)
    }

    @Test
    fun theAcknowledgedRecordingNoticeStaysDismissedAcrossSignOutAndRestart() {
        val graph = plainGraph()
        standIn.signIn(app)
        val driver = graph.nexus!!
        assertTrue(shown(driver) { it.screen == "signed_in" }.notice != null)
        driver.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        shown(driver) { it.screen == "signed_in" && it.notice == null }
        driver.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        shown(driver) { it.screen == "sign_in" }

        val restarted = plainGraph()
        standIn.signIn(app)
        assertNull(shown(restarted.nexus!!) { it.screen == "signed_in" }.notice)
    }

    @Test
    fun eachCompletedPasswordAttemptShowsOneToastEvenWhenTheWordsMatch() = runBlocking {
        val graph = plainGraph()
        standIn.signIn(app)
        val driver = graph.nexus!!
        val said = Channel<String>(Channel.UNLIMITED)
        val listener = launch(start = CoroutineStart.UNDISPATCHED) { graph.toasts.shown.collect { said.send(it) } }
        try {
            val short = PASSWORD.take(7)
            repeat(2) {
                driver.press(buildJsonObject {
                    put("change_password", buildJsonObject {
                        put("current", PASSWORD)
                        put("new", short)
                        put("again", short)
                    })
                })
                assertEquals("A password is 8 to 128 characters, and not your email.", withTimeout(5_000) { said.receive() })
            }
            driver.workers.first().submit {}.get(3, TimeUnit.SECONDS)
            assertTrue(said.tryReceive().isFailure)
        } finally {
            listener.cancel()
        }
    }

    @Test
    fun firstSignInSendsAnEightCharacterPasswordAndRefusesSevenLocally() {
        val driver = nexus(plainGraph())
        val sent = CopyOnWriteArrayList<String>()
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/signin") {
                val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                sent += body.getValue("credential").jsonObject.getValue("code").jsonObject
                    .getValue("new_password").jsonPrimitive.content
            }
            standIn.there(request)
        }
        fun submit(password: String) = driver.press(buildJsonObject {
            put("sign_in_with_code", buildJsonObject {
                put("address", standIn.address)
                put("code", "0123456789AB")
                put("password", password)
                put("again", password)
                put("look", Nexus.look(inside = false, permission = true))
            })
        })

        submit("1234567")
        val refused = shown(driver) { it.signIn.state == "password_not_allowed" }
        assertEquals("A password is 8 to 128 characters, and not your email.", refused.signIn.words)
        assertTrue(standIn.asked.isEmpty())
        // Wait for the rejected press to release its queue slot before pressing again.
        driver.workers.first().submit {}.get(3, TimeUnit.SECONDS)

        submit("12345678")
        shown(driver) { it.screen == "signed_in" }
        assertEquals(listOf("12345678"), sent.toList())
    }

    @Test
    fun changePasswordSendsAnEightCharacterPasswordAndRefusesSevenLocally() {
        plainGraph()
        standIn.signIn(app)
        val driver = app.graph.nexus!!
        val sent = CopyOnWriteArrayList<Pair<String, String>>()
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/change-password") {
                val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                sent += body.getValue("current_password").jsonPrimitive.content to
                    body.getValue("new_password").jsonPrimitive.content
            }
            standIn.there(request)
        }
        fun submit(password: String) = driver.press(buildJsonObject {
            put("change_password", buildJsonObject {
                put("current", "short")
                put("new", password)
                put("again", password)
            })
        })

        submit("1234567")
        val refused = shown(driver) { it.password.state == "not_allowed" }
        assertEquals("A password is 8 to 128 characters, and not your email.", refused.password.words)
        assertFalse("POST /nexus/api/change-password" in standIn.asked)

        submit("12345678")
        shown(driver) { it.password.state == "changed" }
        assertEquals(listOf("short" to "12345678"), sent.toList())
    }

    @Test
    fun passwordBackoffKeepsTheCoresWaitAndAReasonWithoutASecondCountdown() {
        val graph = plainGraph()
        standIn.signIn(app)
        val driver = graph.nexus!!
        until { driver.appSession.value?.takeIf { it.verified } }
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/change-password") standIn.feature("password_backoff")
            else standIn.there(request)
        }
        driver.press(buildJsonObject {
            put("change_password", buildJsonObject {
                put("current", PASSWORD)
                put("new", "a changed fixture password")
                put("again", "a changed fixture password")
            })
        })
        val said = shown(driver) { it.password.state == "too_many_tries" }.password
        assertEquals(12L, said.waitS)
        assertEquals(12L, org.medianexus.music.ui.parts.retryRemaining(said.retryAt))
        assertEquals("Too many password attempts. Try again after the countdown.", said.words)
    }

    @Test
    fun signingInSendsAShortExistingPassword() {
        val driver = nexus(plainGraph())
        val sent = CopyOnWriteArrayList<String>()
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/signin") {
                val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                sent += body.getValue("credential").jsonObject.getValue("password").jsonObject
                    .getValue("password").jsonPrimitive.content
            }
            standIn.there(request)
        }
        driver.press(buildJsonObject {
            put("sign_in", buildJsonObject {
                put("address", standIn.address)
                put("email", "tester@example.org")
                put("password", "short")
            })
        })
        shown(driver) { it.screen == "signed_in" }
        assertEquals(listOf("short"), sent.toList())
    }

    /** **The journal and Diagnostics hear who is signed in from the driver** (the ten cautions,
     *  3, 7): nobody while the notice of what the server records waits to be seen, the account
     *  once it is, Diagnostics signed in and knowing the default `hello` said; nobody after
     *  signing out. */
    @Test
    fun theJournalAndDiagnosticsHearWhoIsSignedInFromTheDriver() {
        val graph = plainGraph()
        standIn.signIn(app)
        val nexus = graph.nexus!!
        val now = shown(nexus) { it.screen == "signed_in" }
        if (now.notice != null) {
            assertNull("recorded before the notice was seen", graph.recording.scope())
            nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        }
        val scope = until { graph.recording.scope() }
        assertEquals(BackendStandIn.BACKEND_ID, scope.backend.content)
        assertEquals("7", scope.number.content)
        val diagnostics = runBlocking { withTimeout(30_000) { graph.recording.diagnostics.settings.first { it.signedIn && it.knowsDefault } } }
        assertTrue("on by default", diagnostics.switchedOn)
        standIn.backendThere = true
        nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        until { if (graph.recording.scope() == null) Unit else null }
        runBlocking { withTimeout(30_000) { graph.recording.diagnostics.settings.first { !it.signedIn } } }
    }

    @Test
    fun statsAreCachedOnlyForTheirLifeAndDeletionWaitsForTheJournal() {
        val graph = plainGraph()
        standIn.signIn(app)
        val nexus = graph.nexus!!
        val scope = until { nexus.appSession.value?.takeIf { it.verified }?.scope }
        nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        until { graph.recording.scope() }
        val account = until { graph.accounts.state.value }
        account.recentlyPlayed.played(org.medianexus.music.net.Song(id = "erased"))
        val localHistory = File(account.account.dirs.data, "history.json")
        until { localHistory.takeIf(File::isFile) }
        var allowDeletion = false
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/events/stats" -> standIn.feature("stats")
                "/nexus/api/grant" -> standIn.feature(if (allowDeletion) "granted" else "wrong_login")
                "/nexus/api/delete-listening-data" -> standIn.feature("signed_out", life = 2)
                else -> standIn.there(request)
            }
        }
        runBlocking {
            val read = nexus.listening.read(scope) as ListeningResult.Done
            assertEquals(0uL, read.value.starts)
            assertEquals(read.value, nexus.listening.cached(scope))
            graph.settings.update { it.copy(offline = true) }
            withTimeout(30_000) { nexus.appSession.first { it?.offline == true } }
            val before = standIn.asked.count { it == "POST /nexus/api/events/stats" }
            assertTrue(nexus.listening.read(scope) is ListeningResult.Error)
            assertEquals(before, standIn.asked.count { it == "POST /nexus/api/events/stats" })
            assertEquals(read.value, nexus.listening.cached(scope))
            graph.settings.update { it.copy(offline = false) }
            withTimeout(30_000) { nexus.appSession.first { it?.offline == false } }
            assertEquals(ListeningResult.Error("That password didn't match. Try again."), nexus.listening.delete(scope, "wrong password"))
            assertFalse(standIn.asked.contains("POST /nexus/api/delete-listening-data"))
            allowDeletion = true
            val deleted = nexus.listening.delete(scope, PASSWORD) as ListeningResult.Done
            assertEquals("2", deleted.value.life.toString())
            assertEquals("2", graph.recording.scope()?.life?.content)
            assertNull(nexus.listening.cached(scope))
            assertEquals(0uL, nexus.listening.cached(deleted.value)?.starts)
            assertTrue(account.recentlyPlayed.state.value.isEmpty())
            assertFalse(localHistory.exists())
        }
    }

    @Test
    fun retryAfterALostDeletionAnswerClearsThePhoneWhenStatsMoveTheLife() {
        val graph = plainGraph()
        standIn.signIn(app)
        val nexus = graph.nexus!!
        val scope = until { nexus.appSession.value?.takeIf { it.verified }?.scope }
        val account = until { graph.accounts.state.value }
        account.recentlyPlayed.played(org.medianexus.music.net.Song(id = "erased"))
        val history = File(account.account.dirs.data, "history.json")
        until { history.takeIf(File::isFile) }
        val damaged = File(history.path + ".damaged").apply { writeText("local damaged copy") }
        nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        until { graph.recording.scope() }
        val spent = java.util.concurrent.atomic.AtomicBoolean()
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/events/stats" -> standIn.feature("stats", life = if (spent.get()) 2 else 1)
                "/nexus/api/grant" -> standIn.feature("granted")
                "/nexus/api/delete-listening-data" -> {
                    check(spent.compareAndSet(false, true))
                    mockwebserver3.MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()
                }
                else -> standIn.there(request)
            }
        }
        runBlocking {
            assertTrue(nexus.listening.delete(scope, PASSWORD) is ListeningResult.Error)
            assertTrue(spent.get() && history.exists() && damaged.exists())
            val retry = nexus.listening.delete(scope, PASSWORD) as ListeningResult.Error
            assertEquals("Your listening history was already deleted.", retry.words)
            assertEquals("2", retry.owner?.life.toString())
            assertTrue(account.recentlyPlayed.state.value.isEmpty())
            assertFalse(history.exists())
            assertFalse(damaged.exists())
            assertEquals(1, standIn.asked.count { it == "POST /nexus/api/delete-listening-data" })
        }
    }

    @Test
    fun confirmationClearsHistoryWhenTheSameSessionHasAlreadyMovedPastItsReply() {
        val graph = plainGraph()
        standIn.signIn(app)
        val scope = until { graph.nexus?.appSession?.value?.takeIf { it.verified }?.scope }
        val account = until { graph.accounts.state.value }
        account.recentlyPlayed.played(org.medianexus.music.net.Song(id = "erased"))
        val history = File(account.account.dirs.data, "history.json")
        until { history.takeIf(File::isFile) }
        var current = scope
        val after = AppScope(JsonObject(scope.wire + ("life" to kotlinx.serialization.json.JsonPrimitive(3))))
        val cleared = mutableListOf<AppScope>()
        val listening = AccountListening({ current }, { _, request ->
            val (kind, life) = when (request.path) {
                "/nexus/api/events/stats" -> "stats" to 1
                "/nexus/api/grant" -> "granted" to 1
                "/nexus/api/delete-listening-data" -> {
                    current = after
                    "signed_out" to 2
                }
                else -> error("unexpected listening request")
            }
            val out = Core.nexusStandIn(buildJsonObject {
                put("kind", kind); put("backend", BackendStandIn.BACKEND_ID); put("life", life); put("count", 1)
            })
            FeatureResult.Checked(out.status, out.bytes.decodeToString())
        }, { matching ->
            cleared += matching
            account.clearRecentlyPlayed(matching)
        })
        assertTrue(runBlocking { listening.delete(scope, PASSWORD) } is ListeningResult.Error)
        assertEquals(listOf(after), cleared)
        assertTrue(account.recentlyPlayed.state.value.isEmpty())
        assertFalse(history.exists())
    }

    @Test
    fun requestsOnlyUseDirectAfterTheCheckedUnconfiguredStatus() {
        val graph = plainGraph()
        standIn.signIn(app)
        val nexus = graph.nexus!!
        until { nexus.appSession.value?.takeIf { it.verified } }
        val results = java.util.concurrent.atomic.AtomicReference("requests_ready")
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/requests") {
                if (results.get() == "failure") mockwebserver3.MockResponse.Builder().code(503).build()
                else standIn.feature(results.get())
            } else standIn.there(request)
        }
        val router = graph.requestsRouter
        fun select(kind: String, next: (org.medianexus.music.requests.RequestsRoute) -> Boolean) = runBlocking {
            val previous = router.route.value
            results.set(kind)
            router.refresh()
            withTimeout(30_000) { router.route.first { it !== previous && next(it) } }
        }
        val usable: (org.medianexus.music.requests.RequestsRoute) -> Boolean = { it is org.medianexus.music.requests.RequestsRoute.Usable }
        val refused: (org.medianexus.music.requests.RequestsRoute) -> Boolean = { it is org.medianexus.music.requests.RequestsRoute.Unavailable }
        select("requests_ready", usable)
        assertNull(router.directEndpoint())
        select("requests_unconfigured", usable)
        assertTrue(router.directEndpoint() != null)
        select("requests_off", refused)
        assertNull(router.directEndpoint())
        select("requests_unconfigured", usable)
        select("requests_denied", refused)
        assertNull(router.directEndpoint())
        select("requests_unconfigured", usable)
        select("failure", refused)
        assertNull(router.directEndpoint())
        select("requests_unconfigured", usable)
        graph.settings.update { it.copy(offline = true) }
        runBlocking { withTimeout(30_000) { nexus.appSession.first { it?.offline == true } } }
        assertNull(router.directEndpoint())
    }

    @Test
    fun directLidarrReadRecoversWhenAKeptConnectionCloses() {
        val graph = plainGraph()
        standIn.signIn(app)
        until { graph.nexus!!.appSession.value?.takeIf { it.verified } }
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/requests") standIn.feature("requests_unconfigured")
            else standIn.there(request)
        }
        graph.requestsRouter.refresh()
        assertTrue(until { graph.requestsRouter.directEndpoint() }.active())
        val drop = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val attempts = AtomicInteger()
        StandIn { request, reply ->
            if (request.target == "/warm") {
                reply.raw("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}")
                if (drop.await(5, TimeUnit.SECONDS)) reply.out.close()
                closed.countDown()
            } else reply.json("{}")
        }.use { lidarr ->
            CoreHttp.dress = { builder ->
                builder.addNetworkInterceptor { chain ->
                    if (chain.request().url.encodedPath == "/requests-list" && attempts.incrementAndGet() == 1) {
                        drop.countDown()
                        check(closed.await(5, TimeUnit.SECONDS))
                    }
                    chain.proceed(chain.request())
                }
            }
            try {
                runBlocking {
                    assertTrue(Core.wireProbe(Core.Probe(url = "${lidarr.address}/warm"), false) is Outcome.Got)
                    assertTrue(Core.wireProbe(Core.Probe(url = "${lidarr.address}/requests-list"), false) is Outcome.Got)
                }
                assertEquals(2, attempts.get())
            } finally {
                drop.countDown()
                CoreHttp.dress = {}
            }
        }
    }

    @Test
    fun signingOutOnTheServerRouteForgetsTheReleasedLidarrSecrets() {
        val graph = plainGraph()
        standIn.signIn(app)
        val nexus = graph.nexus!!
        until { nexus.appSession.value?.takeIf { it.verified } }
        val account = until { graph.accounts.state.value }
        val dir = File(app.noBackupFilesDir, "requests/${account.account.key}")
        val secrets = RequestsSecrets(dir, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray) = sealed
        }, account.account.server, account.account.username)
        assertTrue(secrets.keepKey("http://127.0.0.1:9130", "a test key"))
        assertTrue(secrets.keepToken("http://127.0.0.1:9131", "a test token"))
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/requests") standIn.feature("requests_ready")
            else standIn.there(request)
        }
        graph.requestsRouter.refresh()
        until { (account.requestsNow.value as? RequestsNow.On)?.takeIf { it.server } }
        assertTrue(secrets.exist())
        nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        until { Unit.takeUnless { secrets.exist() } }
    }

    @Test
    fun aNativeListeningFailureIsShownWithoutEndingTheSession() {
        val graph = plainGraph()
        standIn.signIn(app)
        val nexus = graph.nexus!!
        val scope = until { nexus.appSession.value?.takeIf { it.verified }?.scope }
        val malformed = AppScope(buildJsonObject {})
        org.junit.Assert.assertThrows(CoreException::class.java) {
            Core.nexusListening(buildJsonObject { put("scope", malformed.wire); put("step", "stats") })
        }
        val error = ListeningResult.Error("Your Nexus server couldn't complete this action. Try again.")
        runBlocking {
            assertEquals(error, nexus.listening.read(malformed))
            assertEquals(error, nexus.listening.delete(malformed, PASSWORD))
        }
        assertEquals(scope, nexus.appSession.value?.scope)
        assertTrue(graph.session.state.value is SessionState.SignedIn)
    }

    @Test
    fun sendingAgainAfterABatchBeginReplyIsLostReusesTheSavedRequest() {
        val graph = plainGraph()
        standIn.signIn(app)
        until { graph.nexus!!.appSession.value?.takeIf { it.verified } }
        val begins = CopyOnWriteArrayList<JsonObject>()
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else {
                val call = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("call").jsonObject
                when (call.getValue("ask").jsonPrimitive.content) {
                    "status" -> standIn.feature("requests_ready")
                    "begin" -> {
                        begins += call
                        if (begins.size == 1) mockwebserver3.MockResponse.Builder()
                            .onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()
                        else standIn.feature("batch_begun")
                    }
                    "after" -> standIn.feature("batch_done")
                    "batch_lines" -> standIn.feature("batch_lines")
                    else -> error("unexpected batch call")
                }
            }
        }
        graph.requestsRouter.refresh()
        val route = until { (graph.requestsRouter.route.value as? RequestsRoute.Usable)?.takeUnless { it.direct } }
        val dir = java.nio.file.Files.createTempDirectory("nexus-batch-restart").toFile()
        try {
            runBlocking {
                assertTrue(ServerBatch(dir).show(route.status, "First Artist | First Album | First Song", true) != null)
                assertEquals(1, begins.size)
                val reopened = ServerBatch(dir)
                assertEquals("The phone couldn't confirm the previous batch number.", reopened.show(route.status, null, false))
                assertEquals(1, begins.size)
                assertEquals("The previous batch finished. Send the changed batch again.",
                    reopened.show(route.status, "Other Artist | Other Album | Other Song", false))
                assertEquals(2, begins.size)
                assertEquals(begins[0], begins[1])
                assertTrue(dir.listFiles()!!.single().readText().contains("\"job\":9"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun signingOutOfDirectRequestsRevokesTheRememberedBrowserToken() {
        val graph = plainGraph()
        standIn.signIn(app)
        val nexus = graph.nexus!!
        until { nexus.appSession.value?.takeIf { it.verified } }
        val account = until { graph.accounts.state.value }
        val dir = File(app.noBackupFilesDir, "requests/${account.account.key}")
        val secrets = RequestsSecrets(dir, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray) = sealed
        }, account.account.server, account.account.username)
        val revokedAfterSignOut = java.util.concurrent.atomic.AtomicReference<Boolean>()
        StandIn { _, reply ->
            revokedAfterSignOut.set(nexus.appSession.value == null)
            reply.json("{}")
        }.use { service ->
            val settings = RequestsSettings(address = service.address, service = service.address, client = "fixture", signedIn = "Tester")
            account.account.dirs.data.mkdirs()
            File(account.account.dirs.data, "requests.json").writeText(Json.encodeToString(RequestsSettings.serializer(), settings))
            val token = "direct-test-token"
            assertTrue(secrets.keepToken(Core.servicePlace(service.address)!!, token))
            standIn.answer = { request ->
                if (request.url.encodedPath == "/nexus/api/requests") standIn.feature("requests_unconfigured")
                else standIn.there(request)
            }
            graph.requestsRouter.refresh()
            until { graph.requestsRouter.directEndpoint() }
            until { (account.requestsNow.value as? RequestsNow.Off) }
            nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
            assertTrue(service.awaitAsked { it.line == "POST /application/o/revoke/" })
            until { Unit.takeUnless { secrets.exist() } }
            assertTrue(until { revokedAfterSignOut.get() })
            assertTrue(service.asked.single().body.contains("token=$token"))
        }
    }

    @Test
    fun failedDiagnosticsScheduleDoesNotBlockSignInOrSignOut() {
        // An occupied destination refuses the atomic rename, as a full phone would.
        val schedule = File(app.noBackupFilesDir, "nexus-diag-schedule.json")
        schedule.delete()
        assertTrue(schedule.mkdirs())
        File(schedule, "occupied").writeText("test")
        val graph = plainGraph()
        standIn.signIn(app)
        assertTrue(graph.nexusKept.load()!!.session)
        val nexus = graph.nexus!!
        nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        shown(nexus) { it.screen == "sign_in" }
        assertFalse(graph.nexusKept.load()!!.session)
    }

    @Test
    fun signOutRemovesTheSavedLoginEvenWhenTheNoteCannotBeWritten() {
        val graph = plainGraph()
        standIn.signIn(app)
        // Force the sign-in file's replacement to fail while the existing file can be removed.
        val signIn = Graph.signInFile(app)
        assertTrue(signIn.isFile)
        rejectSeals = true
        val nexus = graph.nexus!!
        nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        shown(nexus) { it.screen == "sign_in" }
        until { Unit.takeIf { graph.session.state.value == SessionState.SignedOut } }
        assertFalse(signIn.exists())
    }

    @Test
    fun aFailedSavedKeepEndsWorkingAndDoesNotHandOffTheLogin() {
        standIn.backendThere = true
        val graph = plainGraph()
        refuseSaved = true
        val nexus = nexus(graph)
        press(nexus)
        shown(nexus) { it.signIn.state == "not_kept" }
        assertEquals(SessionState.SignedOut, graph.session.state.value)
        assertFalse(graph.nexusKept.load()!!.session)
        nexus.network(true)
        nexus.workers.first().submit { }.get(10, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals("not_kept", nexus.shown.value?.signIn?.state)
        assertEquals(SessionState.SignedOut, graph.session.state.value)
    }

    @Test
    fun aKeptSignInThatCannotBeTakenOnOffersSignOut() {
        standIn.backendThere = true
        val graph = plainGraph()
        graph.settings.update { it.copy(sharedFor = "old-account", pinnedPlaylists = listOf("a")) }
        val choices = File(app.filesDir, "accounts/old-account/in-step.json")
        assertTrue(choices.mkdirs())
        File(choices, "occupied").writeText("test")
        val nexus = nexus(graph)
        press(nexus)
        val signedIn = shown(nexus) { it.screen == "signed_in" && it.plays }
        until { graph.session.signIn.value.takeIf { it.choicesNotPutAway } }
        assertEquals(SessionState.SignedOut, graph.session.state.value)
        assertEquals(
            org.medianexus.music.R.string.sign_in_choices_not_put_away,
            org.medianexus.music.ui.signin.signedInWithoutPlaybackMessage(signedIn, graph.session.signIn.value),
        )
        nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        shown(nexus) { it.screen == "sign_in" }
        assertFalse(graph.nexusKept.load()!!.session)
    }

    private fun <T : Any> until(what: () -> T?): T = runBlocking {
        withTimeout(30_000) {
            var found = what()
            while (found == null) {
                kotlinx.coroutines.delay(10)
                found = what()
            }
            found
        }
    }

    /** No connection is ever opened (Android 17 drops it, without the permission, where the
     *  name leads inside the house): with the address inside and the permission not held, the
     *  machine says to ask for it. */
    @Test
    fun aFailureInsideTheHouseWithoutThePermissionAsksForIt() {
        val graph = graphWith(inside = true, permission = false)
        val nexus = nexus(graph)
        Nexus.socketsForTests = NeverConnects
        press(nexus)
        val said = shown(nexus) { it.signIn.state == "needs_permission" }
        assertTrue(said.signIn.askPermission || said.askPermission)
    }

    /** The other way round: the address is public from here. Nothing about the permission. */
    @Test
    fun aFailureWithAPublicAddressSaysOnlyThatItCantBeReached() {
        val graph = graphWith(inside = false, permission = false)
        val nexus = nexus(graph)
        Nexus.socketsForTests = NeverConnects
        press(nexus)
        val said = shown(nexus) { it.signIn.state == "cant_reach" }
        assertFalse(said.signIn.askPermission || said.askPermission)
    }

    /** The app's objects, with where an address leads and the permission as the test says
     *  (the build machine cannot be the owner's Wi-Fi). */
    private fun graphWith(inside: Boolean, permission: Boolean): Graph {
        Graph.localForTests = Graph.LocalForTests(inside, permission)
        return plainGraph()
    }

    @Volatile private var rejectSeals = false
    @Volatile private var refuseSaved = false

    /** The app's objects made again, sealing with a box the test runner can open (it has no
     *  Keystore), and made the app's own. */
    private fun plainGraph(beforeSeal: () -> Unit = {}, openSealed: (ByteArray) -> ByteArray? = { it }): Graph {
        runCatching { app.graph.nexus?.stop() }
        return Graph(app, object : org.medianexus.music.store.SecretBox {
            override fun seal(plain: ByteArray): ByteArray {
                beforeSeal()
                if (rejectSeals || (refuseSaved && "\"saved\":" in plain.decodeToString())) {
                    throw java.io.IOException("test write failure")
                }
                return plain
            }
            override fun open(sealed: ByteArray) = openSealed(sealed)
        }).also { graph ->
            App::class.java.getDeclaredField("graph").apply { isAccessible = true }.set(app, graph)
        }
    }

    /** Sockets whose connect is refused at once: no connection is ever opened. */
    private object NeverConnects : javax.net.SocketFactory() {
        private fun refuse(): Nothing = throw java.net.ConnectException("refused, as Android 17 drops it")
        override fun createSocket(): java.net.Socket = object : java.net.Socket() {
            override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) = refuse()
        }
        override fun createSocket(host: String?, port: Int): java.net.Socket = refuse()
        override fun createSocket(host: String?, port: Int, localHost: java.net.InetAddress?, localPort: Int): java.net.Socket = refuse()
        override fun createSocket(host: java.net.InetAddress?, port: Int): java.net.Socket = refuse()
        override fun createSocket(address: java.net.InetAddress?, port: Int, localAddress: java.net.InetAddress?, localPort: Int): java.net.Socket = refuse()
    }

    @After
    fun forget() {
        Graph.localForTests = null
        File(app.noBackupFilesDir, "nexus-signin.sealed").delete()
    }
}
