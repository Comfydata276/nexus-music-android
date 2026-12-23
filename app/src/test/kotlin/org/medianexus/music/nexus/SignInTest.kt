package org.medianexus.music.nexus

import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.medianexus.music.requests.ServerBatch
import org.medianexus.music.store.SecretBox
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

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
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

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
        try {
            retire(app.graph)
        } finally {
            standIn.stop()
        }
    }

    /** Tear down each simulated process while Robolectric still has its ActivityThread. */
    private fun retire(graph: Graph) {
        graph.nexus?.stop()
        graph.http.dispatcher.cancelAll()
        val closing = graph.accounts.state.value?.close()
        runBlocking {
            withTimeout(30_000) {
                graph.scope.coroutineContext[Job]?.cancelAndJoin()
                closing?.join()
            }
        }
        graph.http.connectionPool.evictAll()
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
    fun aFailedRecapAcceptOffersTheNoticeAgainAndNeverSwitchesTheJournal() {
        val graph = plainGraph()
        graph.resumed.value = true
        val release = CountDownLatch(1)
        val arrived = CountDownLatch(1)
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> standIn.feature("hello_recap")
                "/nexus/api/events/recap/notice" -> {
                    val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                    if (body["version"] == JsonPrimitive(4)) {
                        arrived.countDown()
                        release.await(8, TimeUnit.SECONDS)
                        MockResponse.Builder().code(500).build()
                    } else standIn.feature("recap_notice")
                }
                else -> standIn.there(request)
            }
        }
        standIn.signIn(app, advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(20)) })
        val driver = nexus(graph)
        shown(driver) { it.notice != null }
        driver.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        shown(driver) { it.screen == "signed_in" && it.notice == null }
        fun status(stage: String, matches: (RecapStatus) -> Boolean): RecapStatus = runBlocking {
            val found = kotlinx.coroutines.withTimeoutOrNull(8_000) {
                var value = driver.recapStatus.value?.takeIf(matches)
                while (value == null) {
                    ShadowSystemClock.advanceBy(Duration.ofMillis(20))
                    kotlinx.coroutines.delay(20)
                    value = driver.recapStatus.value?.takeIf(matches)
                }
                value
            }
            checkNotNull(found) { "Missing recap status at $stage; asks: ${standIn.asked}" }
        }
        accountNetworkTurn(driver)
        val offered = status("initial offer") { it.notice != null && !it.accepting }
        val waitingBefore = driver.waitingTold.get()
        driver.acceptRecap(offered.scope)
        // Core's own press says the person waits for the server when it must (C53); the phone no
        // longer tells it first (P72 removed P69 ruling 4's tell).
        try {
            val accepting = status("accepting") { it.accepting }
            assertFalse(accepting.confirmed)
            assertEquals("core's words while the Accept is out", "Accepting…", accepting.words)
            assertEquals(waitingBefore, driver.waitingTold.get())
            accountNetworkTurn(driver)
            assertTrue(arrived.await(8, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        val again = status("offer after failure") { !it.accepting }
        assertEquals(offered.notice, again.notice)
        assertFalse(again.confirmed)
        // A 500 is "couldn't reach", in core's words, and the next press tries again (C53).
        assertEquals("Couldn't reach your Nexus server. Try again.", again.words)
        assertTrue(again.unreachable)
        assertNotNull(graph.recording.capture(noticePlay()))
        runBlocking { withTimeout(8_000) { graph.recording.continuation(offered.scope, "unused") } }
        assertFalse(graph.recording.recaps(offered.scope))
        assertFalse(File(app.noBackupFilesDir, "listening-recap").exists())
    }

    /**
     * P74 (acceptance walk X17, fault 3): the account accepted the recap notice on another device
     * while the phone showed it offered. Core does not ask the server again by itself in the same
     * session, so the Settings row went on saying "New recording notice" until Read was opened.
     * When Settings' recap row comes into view, or the app comes to the front with it showing, the
     * row tells core `recap_wanted` (C54; core paces the asks), and core's confirmed answer reaches
     * the row's status within seconds;
     * nothing is accepted from the phone and the journal switches only on that answer.
     */
    @Test
    fun theRecapNoticeAcceptedElsewhereIsSeenWhenTheRowIsWanted() = recapAcceptedElsewhere(paced = false)

    /**
     * P74 R15, the state the test above steps around (it waits past core's 15 s first): Settings'
     * About opened within 15 s of the last ask, so core paces that Wanted away. What the person
     * sees: the row keeps its words (still offered, nothing asked), and it is asked about when the
     * row next comes into view after that. No product change.
     */
    @Test
    fun theRecapRowOpenedWithinFifteenSecondsOfTheLastAskKeepsItsWordsAndAsksWhenNextInView() = recapAcceptedElsewhere(paced = true)

    private fun recapAcceptedElsewhere(paced: Boolean) {
        val graph = plainGraph()
        graph.resumed.value = true
        val acceptedElsewhere = java.util.concurrent.atomic.AtomicBoolean(false)
        val asks = java.util.concurrent.atomic.AtomicInteger()
        val log = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val held = CountDownLatch(1)
        standIn.answer = { request ->
            log += "${request.method} ${request.url.encodedPath}"
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> standIn.feature("hello_recap")
                "/nexus/api/events/recap/notice" -> {
                    val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                    check(body["version"] == null || body["version"] == JsonNull) { "an Accept was sent from the phone: $body" }
                    asks.incrementAndGet()
                    log += "notice asked, accepted=${acceptedElsewhere.get()}"
                    standIn.feature(if (acceptedElsewhere.get()) "recap_notice_accepted" else "recap_notice")
                }
                // (The stand-in has no answer for these: a refusal would end core's confirmation
                // of the server, and with it any ask, until the next check. Held unanswered.)
                "/nexus/api/events/send", "/nexus/api/requests" -> {
                    held.await(20, TimeUnit.SECONDS)
                    MockResponse.Builder().code(503).build()
                }
                else -> standIn.there(request)
            }
        }
        try {
            acceptedElsewhereIsSeen(graph, acceptedElsewhere, asks, log, paced)
        } finally {
            held.countDown()
        }
    }

    private fun acceptedElsewhereIsSeen(graph: Graph, acceptedElsewhere: java.util.concurrent.atomic.AtomicBoolean,
        asks: java.util.concurrent.atomic.AtomicInteger, log: java.util.Queue<String>, paced: Boolean) {
        standIn.signIn(app, advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(20)) })
        val driver = nexus(graph)
        shown(driver) { it.notice != null }
        driver.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        shown(driver) { it.screen == "signed_in" && it.notice == null }
        fun status(stage: String, seconds: Long, matches: (RecapStatus) -> Boolean): RecapStatus? = runBlocking {
            kotlinx.coroutines.withTimeoutOrNull(seconds * 1_000) {
                var value = driver.recapStatus.value?.takeIf(matches)
                while (value == null) {
                    ShadowSystemClock.advanceBy(Duration.ofMillis(20))
                    kotlinx.coroutines.delay(20)
                    value = driver.recapStatus.value?.takeIf(matches)
                }
                value
            }
        }
        accountNetworkTurn(driver)
        val offered = checkNotNull(status("offered", 8) { it.notice != null && !it.confirmed }) { "asks: ${standIn.asked}" }
        // C54: the row's words are core's own (`row_words`), with its row.
        assertEquals("offered", offered.row)
        assertEquals("New recording notice. Read it when you are ready.", offered.rowWords)
        // P74 R14: readable is core's, told by the bridge.
        assertTrue("offered: core calls it readable", offered.readable)
        assertNull(offered.acceptedText)
        // Accepted on the PC: the phone has nothing to tell it so by itself.
        acceptedElsewhere.set(true)
        log += "-- accepted elsewhere"
        val before = asks.get()
        if (paced) {
            // About opened at once, within 15 s of the offer's ask: core paces the Wanted away.
            log += "-- Settings' recap row comes into view within 15 s of the last ask"
            driver.recapWanted()
            Thread.sleep(2_000)
            assertEquals("paced away: nothing asked; $log", before, asks.get())
            val kept = checkNotNull(driver.recapStatus.value)
            assertEquals("the row keeps its words", "offered" to "New recording notice. Read it when you are ready.", kept.row to kept.rowWords)
            assertFalse(kept.confirmed)
            // Nothing asks by itself after: the time passing alone asks nothing.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
            Thread.sleep(1_000)
            assertEquals("nothing asked until the row comes into view again; $log", before, asks.get())
            assertEquals("offered", driver.recapStatus.value?.row)
        }
        assertNull("core asked again by itself (so this test proves nothing)", status("before", 3) { it.confirmed }
            ?.let { log.toList() })
        assertEquals(before, asks.get())
        // (Past core's 15 s between two asks a Wanted starts, from the offer's ask.)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
        log += "-- Settings' recap row comes into view"
        driver.recapWanted()
        val seen = checkNotNull(status("after the row was wanted", 8) { it.confirmed }) {
            "the row still says the notice is new; $log; status ${driver.recapStatus.value?.copy(notice = "")}"
        }
        assertEquals(offered.scope, seen.scope)
        assertEquals("accepted", seen.row)
        assertEquals("Yearly recap recording accepted.", seen.rowWords)
        assertEquals(before + 1, asks.get())
        // P74 R14: accepted, readable, and core's accepted text beside it (so Read always opens it).
        assertTrue(seen.readable)
        assertFalse("core's accepted text", seen.acceptedText.isNullOrBlank())
        // The journal switches only on core's confirmed answer, for that account and life.
        runBlocking { withTimeout(8_000) { while (!graph.recording.recaps(offered.scope)) kotlinx.coroutines.delay(20) } }
    }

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
        // Settle the graph's background writers (e.g. PlayLog.open() renaming .plays.log.*.tmp
        // into plays.log) before walking the folders, so every file finishes into place and no
        // temporary file disappears between listing and reading.
        retire(app.graph)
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
        awaitSignOutNote(driver, before)
        assertNull(graph.accounts.state.value)
        assertTrue(account.api.login.isRefused)
        assertFalse(graph.nexusKept.load()!!.session)
    }

    private fun accountNetworkTurn(driver: Nexus) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        driver.network(true)
    }

    private fun awaitSignOutNote(driver: Nexus, before: Int) {
        // A durable note can need its own same-origin confirmation after sign-out.
        accountNetworkTurn(driver)
        until { Unit.takeIf { "/nexus/api/signout" in standIn.backendAnswered } }
        val sent = standIn.asked.drop(before)
        assertTrue(sent == listOf("POST /nexus/api/signout") ||
            sent == listOf("GET /nexus/api/hello", "POST /nexus/api/signout"))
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
                awaitSignOutNote(driver, before)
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
        standIn.backendThere = true
        driver.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        shown(driver) { it.screen == "sign_in" }
        accountNetworkTurn(driver)
        until { Unit.takeIf { "/nexus/api/signout" in standIn.backendAnswered } }
        // The unstamped reply needs a second hello before the note can be removed.
        // Let that confirmation finish before restarting the simulated process.
        var nextAccountTurn = System.nanoTime()
        until {
            val retired = graph.nexusKept.load()?.notes?.isEmpty() == true
            if (!retired && System.nanoTime() >= nextAccountTurn) {
                nextAccountTurn = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_000)
                accountNetworkTurn(driver)
            }
            Unit.takeIf { retired }
        }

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
    fun overviewStaysInPlaceOnFailureAndDeletionWaitsForTheJournal() = overviewAndDeletion(unreadableDuringTheDelete = false)

    /**
     * P74, the state the test above stepped around, now taken by core (C61, pinned in P80):
     * another call's answer that cannot be read (a 404, a proxy's page) lands while the delete is
     * out. Core takes the delete's own stamped answer (its life moved) once the server is checked
     * again, so the delete is done, its history cleared, and nothing says "Sign in again".
     */
    @Test
    fun aDeleteOutWhenAnotherAnswerCannotBeReadIsDoneOrSaysNothingWasDeleted() = overviewAndDeletion(unreadableDuringTheDelete = true)

    private fun overviewAndDeletion(unreadableDuringTheDelete: Boolean) {
        val graph = plainGraph()
        var allowDeletion = false
        val failing = java.util.concurrent.atomic.AtomicBoolean(false)
        // The journal's upload of the play above is held to the end: this stand-in has no answer
        // for it, and its 404 landing while the delete was out failed P74's gate (the state is
        // the ignored test's, `unreadableDuringTheDelete`).
        val uploadHeld = CountDownLatch(1)
        val deleteAsked = CountDownLatch(1)
        val unreadableSent = CountDownLatch(1)
        val lifeNow = java.util.concurrent.atomic.AtomicLong(1L)
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> standIn.feature("hello_overview")
                "/nexus/api/events/overview" -> if (failing.get()) mockwebserver3.MockResponse.Builder().code(503).build()
                    else standIn.feature(if (lifeNow.get() > 1L) "overview_empty" else "overview", life = lifeNow.get())
                "/nexus/api/events/stats" -> standIn.feature("stats", life = lifeNow.get())
                "/nexus/api/grant" -> standIn.feature(if (allowDeletion) "granted" else "wrong_login")
                "/nexus/api/delete-listening-data" -> {
                    if (unreadableDuringTheDelete) {
                        deleteAsked.countDown()
                        unreadableSent.await(10, TimeUnit.SECONDS)
                    }
                    lifeNow.set(2L)
                    standIn.feature("signed_out", life = 2)
                }
                "/nexus/api/events/send" -> {
                    uploadHeld.await(30, TimeUnit.SECONDS)
                    mockwebserver3.MockResponse.Builder().code(503).build()
                }
                "/nexus/api/devices" -> if (unreadableDuringTheDelete) {
                    deleteAsked.await(20, TimeUnit.SECONDS)
                    mockwebserver3.MockResponse.Builder().code(404).build().also { unreadableSent.countDown() }
                } else standIn.there(request)
                else -> standIn.there(request)
            }
        }
        standIn.signIn(app)
        val nexus = graph.nexus!!
        val scope = until { nexus.appSession.value?.takeIf { it.verified && it.statsOverview }?.scope }
        nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        until { graph.recording.scope() }
        val account = until { graph.accounts.state.value }
        account.recentlyPlayed.played(org.medianexus.music.net.Song(id = "erased"))
        val localHistory = File(account.account.dirs.data, "history.json")
        until { localHistory.takeIf(File::isFile) }
        try { runBlocking {
            nexus.listening.open(0)
            val today = withTimeout(30_000) { nexus.listening.state.first { it.period == 0 && it.status == "ready" && it.view != null } }
            assertEquals(2L, today.view!!.starts)
            assertEquals(listOf("1" to "minute listened", "2" to "song starts", "2" to "different songs", "1" to "artist"), today.view.figures)

            nexus.listening.selectPeriod(1)
            val week = withTimeout(30_000) { nexus.listening.state.first { it.period == 1 && it.status == "ready" && it.view != null } }
            assertNotNull(week.view)

            // Refresh failure keeps the loaded view for the same key and surfaces error words.
            failing.set(true)
            nexus.listening.refresh(force = true)
            val failed = withTimeout(30_000) { nexus.listening.state.first { it.period == 1 && it.status == "error" } }
            assertEquals(week.view, failed.view)
            assertNotNull(failed.words)
            failing.set(false)

            // Offline clears displayed stats and sends zero overview calls.
            graph.settings.update { it.copy(offline = true) }
            withTimeout(30_000) { nexus.appSession.first { it?.offline == true } }
            val before = standIn.asked.count { it == "POST /nexus/api/events/overview" }
            nexus.listening.refresh(force = true)
            assertEquals(before, standIn.asked.count { it == "POST /nexus/api/events/overview" })

            // Returning online rechecks the origin before an account write carries credentials.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            graph.settings.update { it.copy(offline = false) }
            withTimeout(30_000) { nexus.appSession.first { it?.offline == false && it.verified } }
            assertEquals(ListeningResult.Error("That password didn't match. Try again."), nexus.listening.delete(scope, "wrong password"))
            assertFalse(standIn.asked.contains("POST /nexus/api/delete-listening-data"))
            allowDeletion = true
            val askedBefore = standIn.asked.size
            val result = if (unreadableDuringTheDelete) clockRunning { nexus.listening.delete(scope, PASSWORD) }
                else nexus.listening.delete(scope, PASSWORD)
            // (A failure here names itself: the delete's words, the session then, what was asked.)
            val deleted = result as? ListeningResult.Done ?: throw AssertionError(
                "the delete answered $result; asked for ${scope.wire}; the session now " +
                    "${nexus.appSession.value?.let { it.scope.wire.toString() + " offline=" + it.offline + " verified=" + it.verified }}; " +
                    "asked for it ${standIn.asked.drop(askedBefore)}; before it ${standIn.asked.take(askedBefore).takeLast(16)}",
            )
            assertEquals("2", deleted.value.life.toString())
            assertEquals("2", graph.recording.scope()?.life?.content)
            nexus.listening.open(0)
            val afterDelete = withTimeout(30_000) { nexus.listening.state.first { it.period == 0 && it.status == "ready" && it.scope == deleted.value && it.view != null } }
            assertEquals(0L, afterDelete.view!!.starts)
            assertTrue(account.recentlyPlayed.state.value.isEmpty())
            assertFalse(localHistory.exists())
        } } finally {
            uploadHeld.countDown()
        }
    }

    @Test
    fun aCutDeletionAnswerIsReconciledByCoreAndClearsThePhoneWhenStatsMoveTheLife() {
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
        val reconcileStatsArrived = CountDownLatch(1)
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/events/stats" -> {
                    if (spent.get()) reconcileStatsArrived.countDown()
                    standIn.feature("stats", life = if (spent.get()) 2 else 1)
                }
                "/nexus/api/grant" -> standIn.feature("granted")
                "/nexus/api/delete-listening-data" -> {
                    check(spent.compareAndSet(false, true))
                    mockwebserver3.MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()
                }
                else -> standIn.there(request)
            }
        }
        // P80 (C61 R5, K6): the delete was written and its answer cut. Core checks the server
        // and reads the stats itself (the line's clock running, as on a phone): the life moved,
        // so it was done. Before C61 this said nothing useful and a second press found it
        // "already deleted"; now the first press ends done, and nothing is sent twice.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        val began = System.nanoTime()
        val deleted = clockRunning(after = reconcileStatsArrived) { nexus.listening.delete(scope, PASSWORD) }
        val tookMs = (System.nanoTime() - began) / 1_000_000
        println("SignInTest.aCutDeletionAnswerIsReconciledByCore: ${tookMs} ms -> $deleted")
        assertEquals("2", ((deleted as ListeningResult.Done).value.life).toString())
        assertTrue(spent.get())
        until { Unit.takeIf { account.recentlyPlayed.state.value.isEmpty() && !history.exists() && !damaged.exists() } }
        assertEquals(1, standIn.asked.count { it == "POST /nexus/api/delete-listening-data" })
        // A second press finds it already deleted, and sends no second delete.
        accountNetworkTurn(nexus)
        val retry = clockRunning { nexus.listening.delete(scope, PASSWORD) } as ListeningResult.Error
        assertEquals("Your listening history was already deleted.", retry.words)
        // (P80 closing round C4: said for the session at the life the delete moved it to.)
        assertEquals(JsonPrimitive(2), retry.owner?.life)
        assertEquals(1, standIn.asked.count { it == "POST /nexus/api/delete-listening-data" })
    }

    /**
     * P80 hostile orders: signed in with history in hand and on disk, the recap notice seen, and
     * the backend standing in for the delete. `doesIt` says whether the server carries the delete
     * out (its stats then show the new life); `answer` is what comes back for it.
     */
    private inner class DeleteRig {
        val graph = plainGraph()
        val nexus: Nexus
        val scope: AppScope
        val account: org.medianexus.music.AccountGraph
        val history: File
        val deletes = AtomicInteger()
        val arrived = CountDownLatch(1)
        val reconcileStatsArrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var doesIt = true
        @Volatile var spent = false
        @Volatile var answer: () -> MockResponse = { standIn.feature("signed_out", life = 2) }

        init {
            standIn.signIn(app)
            nexus = graph.nexus!!
            scope = until { nexus.appSession.value?.takeIf { it.verified }?.scope }
            account = until { graph.accounts.state.value }
            account.recentlyPlayed.played(org.medianexus.music.net.Song(id = "erased"))
            history = File(account.account.dirs.data, "history.json")
            until { history.takeIf(File::isFile) }
            nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
            until { graph.recording.scope() }
            standIn.answer = { request ->
                when (request.url.encodedPath) {
                    "/nexus/api/events/stats" -> {
                        if (deletes.get() > 0) reconcileStatsArrived.countDown()
                        standIn.feature("stats", life = if (spent) 2 else 1)
                    }
                    "/nexus/api/events/overview" -> standIn.feature("overview", life = if (spent) 2 else 1)
                    "/nexus/api/grant" -> standIn.feature("granted")
                    "/nexus/api/delete-listening-data" -> {
                        deletes.incrementAndGet()
                        if (doesIt) spent = true
                        arrived.countDown()
                        answer()
                    }
                    else -> standIn.there(request)
                }
            }
        }

        fun deleteAsync() = kotlinx.coroutines.GlobalScope.async(Dispatchers.IO) { nexus.listening.delete(scope, PASSWORD) }

        fun awaitArrived() = assertTrue("the delete reached the server", arrived.await(30, TimeUnit.SECONDS))

        fun cleared() = account.recentlyPlayed.state.value.isEmpty() && !history.exists()
    }

    /** Holds an answer until `release`, or for `seconds` at most (a late answer). */
    private fun held(rig: DeleteRig, seconds: Long, then: () -> MockResponse): () -> MockResponse = {
        rig.release.await(seconds, TimeUnit.SECONDS)
        then()
    }

    private fun lateDelete(seconds: Long) {
        val rig = DeleteRig()
        rig.answer = held(rig, seconds) { standIn.feature("signed_out", life = 2) }
        try {
            val result = clockRunning(after = rig.arrived) { rig.nexus.listening.delete(rig.scope, PASSWORD) }
            // Late within the read limit, core takes the answer; later, the call ends unsure and
            // core's reconciliation reads the server's stats: the life moved, so it was done.
            val done = result as? ListeningResult.Done ?: throw AssertionError("late by $seconds s: $result")
            assertEquals("2", done.value.life.toString())
            until { Unit.takeIf { rig.cleared() } }
            assertEquals(1, rig.deletes.get())
        } finally {
            rig.release.countDown()
        }
    }

    /**
     * P80 closing round (C1): the phone cannot write its kept sign-in at the delete's new life
     * (storage full). Core decided the delete was done; that verdict still reaches the person,
     * promptly (not at the caller's own limit), the history on the phone is still cleaned, and
     * the failure to keep is said on its own (the sign-in's "not kept"), not in its place.
     */
    @Test
    fun aDoneDeleteIsSaidAndCleanedWhenTheSignInCannotBeKeptAtTheNewLife() = runBlocking {
        val rig = DeleteRig()
        rig.nexus.featureWithinMs = 15_000
        val said = Channel<String>(Channel.UNLIMITED)
        val listener = launch(start = CoroutineStart.UNDISPATCHED) { rig.graph.toasts.shown.collect { said.send(it) } }
        try {
            refuseSaved = true
            val started = System.nanoTime()
            val result = clockRunning(after = rig.arrived) { rig.nexus.listening.delete(rig.scope, PASSWORD) }
            val took = (System.nanoTime() - started) / 1_000_000
            val done = result as? ListeningResult.Done ?: throw AssertionError("the verdict was lost: $result after $took ms")
            assertEquals("2", done.value.life.toString())
            assertTrue("delivered at the caller's limit ($took ms), not as core decided", took < 10_000)
            until { Unit.takeIf { rig.cleared() } }
            assertEquals(1, rig.deletes.get())
            // The keep's failure, in its own words, beside the verdict.
            shown(rig.nexus) { it.signIn.state == "not_kept" }
            assertEquals("Your listening history was deleted.", withTimeout(10_000) { said.receive() })
        } finally {
            refuseSaved = false
            listener.cancel()
        }
    }

    @Test
    fun aDeleteAnsweredASecondLateIsDone() = lateDelete(1)

    @Test
    fun aDeleteAnsweredTenSecondsLateIsDone() = lateDelete(10)

    @Test
    fun aDeleteAnsweredFortySecondsLateIsDoneByCoresReconciliation() = lateDelete(40)

    /** P80 N2: the delete's answer spoiled each way (a proxy's HTML 502, a JSON 404, cut before
     *  it starts, cut part-way, not JSON at all), done or not at the server. */
    private val spoiledAnswers = mapOf<String, () -> MockResponse>(
        "html502" to {
            MockResponse.Builder().code(502).setHeader("Content-Type", "text/html")
                .body("<html><body><h1>502 Bad Gateway</h1></body></html>").build()
        },
        "json404" to {
            MockResponse.Builder().code(404).setHeader("Content-Type", "application/json")
                .body("""{"error":"not found"}""").build()
        },
        "cutBeforeItStarts" to {
            MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()
        },
        "cutPartWay" to {
            MockResponse.Builder().setHeader("Content-Type", "application/json").body("{\"kind\":\"del" + " ".repeat(64))
                .onResponseBody(mockwebserver3.SocketEffect.CloseSocket()).build()
        },
        "unreadable" to {
            MockResponse.Builder().setHeader("Content-Type", "application/json").body("{\"kind\":").build()
        },
    )

    /** The end follows the server's record. Done there: said done, and the history goes. Not
     *  done there: never said done, the sheet keeps its words, the history stays. Either way one
     *  delete is sent. */
    private fun spoiledDelete(how: String, doesIt: Boolean) {
        val rig = DeleteRig()
        rig.doesIt = doesIt
        rig.answer = spoiledAnswers.getValue(how)
        // Clear sign-in's HELLO_FLOOR_MS (1,000 ms) so post-cut reconciliation hello goes at once.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        val began = System.nanoTime()
        val result = if (doesIt) {
            // Done at the server: run the line clock at 1x real time (as on a phone) so core's
            // RECONCILE_MS = 10,000 ms stays 10 real seconds instead of being compressed to 1 s.
            clockRunning(after = rig.arrived, stepMs = 250L, sleepMs = 250L) { rig.nexus.listening.delete(rig.scope, PASSWORD) }
        } else {
            // Not done: start the 10x clock only after the first post-delete reconciliation stats
            // look arrives, so post-cut hello + stats never race the 10 s reconciliation deadline.
            clockRunning(after = rig.reconcileStatsArrived, stepMs = 250L, sleepMs = 25L) { rig.nexus.listening.delete(rig.scope, PASSWORD) }
        }
        val tookMs = (System.nanoTime() - began) / 1_000_000
        if (doesIt) println("SignInTest.spoiledDelete($how, done): ${tookMs} ms -> $result")
        val case = "$how, ${if (doesIt) "done" else "not done"} at the server: $result; asked ${standIn.asked.takeLast(12)}"
        assertEquals(case, 1, rig.deletes.get())
        if (doesIt) {
            assertTrue(case, result is ListeningResult.Done)
            until { Unit.takeIf { rig.cleared() } }
        } else {
            val error = result as? ListeningResult.Error ?: throw AssertionError(case)
            // Said from the server's own record, not for want of looking: core asked it.
            assertEquals("the server was not looked at: $case", 0L, rig.reconcileStatsArrived.count)
            assertTrue(case, error.words.isNotBlank() && !error.elsewhere)
            assertFalse(case, rig.cleared())
        }
    }

    @Test fun aDeleteAnsweredByAProxysHtml502DoneAtTheServerIsDone() = spoiledDelete("html502", true)
    @Test fun aDeleteAnsweredByAProxysHtml502NotDoneAtTheServerIsNeverSaidDone() = spoiledDelete("html502", false)
    @Test fun aDeleteAnsweredByAJson404DoneAtTheServerIsDone() = spoiledDelete("json404", true)
    @Test fun aDeleteAnsweredByAJson404NotDoneAtTheServerIsNeverSaidDone() = spoiledDelete("json404", false)
    @Test fun aDeleteAnswerCutBeforeItStartsDoneAtTheServerIsDone() = spoiledDelete("cutBeforeItStarts", true)
    @Test fun aDeleteAnswerCutBeforeItStartsNotDoneAtTheServerIsNeverSaidDone() = spoiledDelete("cutBeforeItStarts", false)
    @Test fun aDeleteAnswerCutPartWayDoneAtTheServerIsDone() = spoiledDelete("cutPartWay", true)
    @Test fun aDeleteAnswerCutPartWayNotDoneAtTheServerIsNeverSaidDone() = spoiledDelete("cutPartWay", false)
    @Test fun aDeleteAnswerUnreadableDoneAtTheServerIsDone() = spoiledDelete("unreadable", true)
    @Test fun aDeleteAnswerUnreadableNotDoneAtTheServerIsNeverSaidDone() = spoiledDelete("unreadable", false)

    /** P80 N1, N2: signed out while the delete is out. The end is said for that account (a toast,
     *  never on the next sheet), nothing hangs, and nothing of it is left in hand. */
    @Test
    fun aDeleteOutAtASignOutEndsForThatAccount() = runBlocking {
        val rig = DeleteRig()
        rig.answer = held(rig, 30) { standIn.feature("signed_out", life = 2) }
        val said = Channel<String>(Channel.UNLIMITED)
        val listener = launch(start = CoroutineStart.UNDISPATCHED) { rig.graph.toasts.shown.collect { said.send(it) } }
        try {
            val out = rig.deleteAsync()
            rig.awaitArrived()
            rig.nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
            shown(rig.nexus) { it.screen == "sign_in" }
            rig.release.countDown()
            val result = withTimeout(130_000) { out.await() } as ListeningResult.Error
            assertTrue(result.elsewhere)
            val words = withTimeout(10_000) { said.receive() }
            assertTrue(words, words.contains("signed out"))
            val playLog = File(rig.history.parentFile, "plays.log")
            if (words == "The listening history of the account you signed out of was deleted.") {
                // Said done: that account's history went before the words.
                assertFalse(words, rig.history.exists() || playLog.exists())
            } else {
                // Not known: the sign-out's own clean-up takes it.
                until { Unit.takeIf { !rig.history.exists() && !playLog.exists() } }
            }
            assertEquals(1, rig.deletes.get())
        } finally {
            rig.release.countDown()
            listener.cancel()
        }
    }

    /** P80 N1: the server ends the session (a forced sign-out) while the delete is out. */
    @Test
    fun aDeleteOutAtAForcedSignOutEndsAndNothingHangs() = runBlocking {
        val rig = DeleteRig()
        rig.answer = held(rig, 30) { standIn.feature("signed_out", life = 2) }
        try {
            val out = rig.deleteAsync()
            rig.awaitArrived()
            val before = standIn.answer
            standIn.answer = { request ->
                if (request.url.encodedPath == "/nexus/api/hello" || request.url.encodedPath == "/nexus/api/devices") standIn.feature("forced_out")
                else before!!(request)
            }
            accountNetworkTurn(rig.nexus)
            val result = clockRunning { withTimeout(130_000) { out.await() } }
            assertTrue("$result", result is ListeningResult.Done || (result as ListeningResult.Error).words.isNotBlank())
            assertEquals(1, rig.deletes.get())
        } finally {
            rig.release.countDown()
        }
    }

    /** P80 N1: the process frozen with the delete out (the line's clock jumps on at the thaw):
     *  the end comes in words, and nothing hangs. */
    @Test
    fun aDeleteOutWhileTheAppIsFrozenEndsInWordsAtTheThaw() = runBlocking {
        val rig = DeleteRig()
        rig.answer = held(rig, 30) { standIn.feature("signed_out", life = 2) }
        try {
            val out = rig.deleteAsync()
            rig.awaitArrived()
            ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
            rig.release.countDown()
            accountNetworkTurn(rig.nexus)
            val result = clockRunning { withTimeout(130_000) { out.await() } }
            when (result) {
                is ListeningResult.Done -> until { Unit.takeIf { rig.cleared() } }
                is ListeningResult.Error -> assertTrue(result.words.isNotBlank())
            }
            assertEquals(1, rig.deletes.get())
        } finally {
            rig.release.countDown()
        }
    }

    /** P80: the same delete pressed twice while the first is out: one delete is sent, and both
     *  presses end. */
    @Test
    fun theSameDeletePressedTwiceSendsOneDelete() = runBlocking {
        val rig = DeleteRig()
        rig.answer = held(rig, 30) { standIn.feature("signed_out", life = 2) }
        try {
            val first = rig.deleteAsync()
            rig.awaitArrived()
            val second = rig.deleteAsync()
            Thread.sleep(500)
            rig.release.countDown()
            val ends = clockRunning { withTimeout(130_000) { listOf(first.await(), second.await()) } }
            assertTrue("$ends", ends.any { it is ListeningResult.Done })
            for (end in ends) assertTrue("$ends", end is ListeningResult.Done || (end as ListeningResult.Error).words.isNotBlank())
            assertEquals(1, rig.deletes.get())
            until { Unit.takeIf { rig.cleared() } }
        } finally {
            rig.release.countDown()
        }
    }

    /** P80: the app ended with the delete out and started again: nothing is sent again, the
     *  server's record decides, and the history is not left in hand once the new life is read. */
    @Test
    fun theAppEndedWithADeleteOutAndStartedAgainSendsNothingTwice() {
        val rig = DeleteRig()
        rig.answer = held(rig, 30) { standIn.feature("signed_out", life = 2) }
        val out = rig.deleteAsync()
        try {
            rig.awaitArrived()
            // The next start's backend offers today's figures (and so the life they carry).
            val rigs = standIn.answer!!
            standIn.answer = { request ->
                if (request.url.encodedPath == "/nexus/api/hello") standIn.feature("hello_overview") else rigs(request)
            }
            val restored = plainGraph()
            restored.resumed.value = true
            rig.release.countDown()
            val ended = runBlocking { withTimeout(30_000) { out.await() } }
            assertTrue("$ended", ended is ListeningResult.Done || (ended as ListeningResult.Error).words.isNotBlank())
            val driver = nexus(restored)
            clockRunning { until { driver.appSession.value?.takeIf { it.statsOverview && it.verified }?.scope } }
            accountNetworkTurn(driver)
            driver.listening.open(0)
            // The server's record decides: the new life read, the old history is not in hand.
            clockRunning { until { driver.appSession.value?.scope?.life?.takeIf { it == JsonPrimitive(2) } } }
            until { Unit.takeIf { !rig.history.exists() && restored.accounts.state.value?.recentlyPlayed?.state?.value?.isEmpty() == true } }
            accountNetworkTurn(driver)
            Thread.sleep(500)
            assertEquals(1, rig.deletes.get())
        } finally {
            rig.release.countDown()
        }
    }

    /** P80 N3: Accept then Later while the Accept is out: the press ends with Later, nothing is
     *  accepted from the failure, and nothing goes again later. */
    @Test
    fun acceptThenLaterWhileTheAcceptIsOutAcceptsNothingAndSendsNothingLater() {
        val graph = plainGraph()
        graph.resumed.value = true
        val release = CountDownLatch(1)
        val arrived = CountDownLatch(1)
        val accepts = AtomicInteger()
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> standIn.feature("hello_recap")
                "/nexus/api/events/recap/notice" -> {
                    val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                    if (body["version"] == JsonPrimitive(4)) {
                        accepts.incrementAndGet()
                        arrived.countDown()
                        release.await(30, TimeUnit.SECONDS)
                        MockResponse.Builder().code(500).build()
                    } else standIn.feature("recap_notice")
                }
                else -> standIn.there(request)
            }
        }
        standIn.signIn(app, advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(20)) })
        val driver = nexus(graph)
        shown(driver) { it.notice != null }
        driver.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        shown(driver) { it.screen == "signed_in" && it.notice == null }
        fun status(matches: (RecapStatus) -> Boolean): RecapStatus = runBlocking {
            withTimeout(8_000) {
                var value = driver.recapStatus.value?.takeIf(matches)
                while (value == null) {
                    ShadowSystemClock.advanceBy(Duration.ofMillis(20))
                    kotlinx.coroutines.delay(20)
                    value = driver.recapStatus.value?.takeIf(matches)
                }
                value
            }
        }
        accountNetworkTurn(driver)
        val offered = status { it.notice != null && !it.accepting }
        driver.acceptRecap(offered.scope)
        try {
            status { it.accepting }
            accountNetworkTurn(driver)
            assertTrue(arrived.await(8, TimeUnit.SECONDS))
            driver.recapLater()
            // The Accept was written: core ends it when its answer comes (here a failure), not
            // before. (Releasing it here, not at the server's own 8 s limit, keeps this order
            // fixed: the two timers raced when both were 8 s.)
            release.countDown()
            runBlocking { withTimeout(20_000) { driver.recapStatus.first { it == null || !it.accepting } } }
        } finally {
            release.countDown()
        }
        // Long past the press's hold: nothing went again, and nothing is recorded in the recap form.
        repeat(40) { ShadowSystemClock.advanceBy(Duration.ofSeconds(5)); Thread.sleep(25) }
        accountNetworkTurn(driver)
        Thread.sleep(300)
        assertEquals(1, accepts.get())
        assertFalse(driver.recapStatus.value?.confirmed == true)
        assertFalse(graph.recording.recaps(offered.scope))
    }

    /** P80: the line's clock runs at 1x real time while `work` does, as on a phone, so core's own
     *  checks and reconciliation come due without compressing core's 10 s reconcile, 17 s hello,
     *  18 s parked-reply, or 22 s app-call flight windows. When `after` is given, ticking waits
     *  for that latch first. Pass a faster `stepMs`/`sleepMs` only after the in-flight handshake
     *  has reached the server and a test deliberately expires a fixed window (e.g. not-done
     *  reconciliation in `spoiledDelete`). */
    private fun <T> clockRunning(
        after: CountDownLatch? = null,
        stepMs: Long = 250L,
        sleepMs: Long = 250L,
        work: suspend () -> T,
    ): T {
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val ticker = Thread {
            try {
                after?.await()
                while (running.get()) {
                    ShadowSystemClock.advanceBy(Duration.ofMillis(stepMs))
                    Thread.sleep(sleepMs)
                }
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; start() }
        try {
            return runBlocking { work() }
        } finally {
            running.set(false)
            ticker.interrupt()
            ticker.join()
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
        // P80: the delete's own answer says done (life 2) and the session is already past it
        // (life 3): done, said as done (before P80 it said "Sign in again"), and the history
        // cleared at the life the session is at now.
        assertEquals(ListeningResult.Done(after), runBlocking { listening.delete(scope, PASSWORD) })
        assertEquals(listOf(after), cleared)
        assertTrue(account.recentlyPlayed.state.value.isEmpty())
        assertFalse(history.exists())
    }

    @Test
    fun requestsRetainTheLastDecisionDuringAnOutageAndRevokeTheOldEndpoint() {
        val graph = plainGraph()
        standIn.signIn(app)
        val person = until { graph.nexus!!.appSession.value?.takeIf { it.verified }?.scope?.person }
        val results = java.util.concurrent.atomic.AtomicReference("requests_ready")
        val probes = java.util.concurrent.atomic.AtomicInteger()
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/requests") {
                val kind = results.get()
                probes.incrementAndGet()
                if (kind == "failure") mockwebserver3.MockResponse.Builder().code(503).build()
                else standIn.feature(kind)
            } else standIn.there(request)
        }
        val router = graph.requestsRouter
        assertFalse(router.access.value.showsRequests)
        assertEquals(0, probes.get())
        graph.resumed.value = true
        val ready = until { router.forPerson(person) }
        assertTrue(router.access.value.reachable)
        fun select(kind: String, observation: String) {
            results.set(kind)
            router.refresh()
            until { router.access.value.takeIf { it.observation == observation } }
        }
        select("requests_away", "unavailable")
        assertTrue(router.access.value.showsRequests)
        assertFalse(ready.active())
        assertEquals(ready, router.access.value.endpoint)
        select("requests_ready", "server")
        assertEquals(ready, router.forPerson(person))
        select("requests_unconfigured", "disabled")
        assertFalse(router.access.value.showsRequests)
        assertTrue(router.access.value.disabled)
        select("failure", "unavailable")
        assertTrue(router.access.value.disabled)
        accountNetworkTurn(graph.nexus!!)
        select("requests_ready", "server")
        assertFalse(ready.active())
        val current = until { router.forPerson(person) }
        graph.resumed.value = false
        assertFalse(current.active())
        val parked = probes.get()
        router.refresh()
        Thread.sleep(250)
        assertEquals(parked, probes.get())
        graph.resumed.value = true
        until { probes.get().takeIf { it == parked + 1 } }
        assertEquals(current, router.forPerson(person))
    }

    /** P99: a router of its own on a signed-in session, with short waits; `answer` is told which ask it is.
     *  `during` gets the router, the switch its screen is on by, and the times of the asks. */
    private fun p99Asks(waits: List<Long> = listOf(150L, 300L, 450L), interval: Long = 60_000L,
        onCheck: () -> Unit = {}, answer: (Int, AtomicBoolean) -> mockwebserver3.MockResponse, during: suspend (org.medianexus.music.requests.RequestsRouter, MutableStateFlow<Boolean>, List<Long>) -> Unit) {
        val graph = plainGraph()
        standIn.signIn(app)
        val nexus = graph.nexus!!
        until { nexus.appSession.value?.takeIf { it.verified } }
        val asks = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val awake = AtomicBoolean(true)
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/requests") {
                asks += System.nanoTime() / 1_000_000
                answer(asks.size, awake)
            } else standIn.there(request)
        }
        val front = MutableStateFlow(true)
        val router = org.medianexus.music.requests.RequestsRouter(front, { onCheck(); awake.get() }, interval, interval, waits)
        runBlocking {
            val following = launch(Dispatchers.Default) { router.follow(nexus) }
            // (The phone's clock stands still in a test; core checks the server a second after a failed call.)
            val clock = launch { while (true) { kotlinx.coroutines.delay(20); org.robolectric.shadows.ShadowSystemClock.advanceBy(20, TimeUnit.MILLISECONDS) } }
            try { during(router, front, asks) } finally { clock.cancelAndJoin(); following.cancelAndJoin() }
        }
    }
    private fun p99Cut() = mockwebserver3.MockResponse.Builder().onRequestStart(mockwebserver3.SocketEffect.ShutdownConnection).build()

    @Test
    fun p102bRefusedChecksKeepTheLastDecisionAndRetryFurtherApart() {
        val attempts = CopyOnWriteArrayList<Long>()
        val watching = AtomicBoolean(false)
        val waits = listOf(150L, 300L, 450L)
        p99Asks(waits, interval = 1_500, onCheck = {
            if (watching.get()) attempts += System.nanoTime() / 1_000_000
        }, answer = { _, _ -> standIn.feature("requests_ready") }) { router, _, asks ->
            val last = withTimeout(5_000) { router.access.first { it.reachable } }
            assertTrue(last.showsRequests)
            kotlinx.coroutines.coroutineScope {
                val free = CountDownLatch(1)
                val started = CountDownLatch(CoreHttp.LOOKING)
                val held = List(CoreHttp.LOOKING) {
                    async(start = CoroutineStart.UNDISPATCHED) {
                        CoreHttp.looking { started.countDown(); free.await(10, TimeUnit.SECONDS) }
                    }
                }
                val waiting = try {
                    // Warm workers also take their work off the queue. Let them take all four
                    // calls before filling the waiting places, or the test itself can be refused.
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    val queued = List(CoreHttp.LOOKING_WAITING) {
                        async(start = CoroutineStart.UNDISPATCHED) { CoreHttp.looking { true } }
                    }
                    // Only the router checks the foreground before each scheduled attempt.
                    // No worker is free to reach the server or check it again inside the call.
                    watching.set(true)
                    withTimeout(5_000) {
                        while (attempts.size < 3) kotlinx.coroutines.delay(10)
                    }
                    kotlinx.coroutines.delay(50)
                    assertEquals("locally refused checks do not reach the server", 1, asks.size)
                    assertEquals("no outage or change of decision", last, router.access.value)
                    assertEquals(last.endpoint, router.liveEndpoint.value)
                    queued
                } finally { watching.set(false); free.countDown() }
                (held + waiting).forEach { assertTrue(it.await()) }
            }
            withTimeout(3_000) { while (asks.size < 2) kotlinx.coroutines.delay(10) }
            val gaps = (attempts + asks[1]).zipWithNext { a, b -> b - a }
            assertEquals(3, gaps.size)
            for (i in waits.indices) assertTrue("spaced retry $i: $gaps", gaps[i] >= waits[i] && gaps[i] < 1_500)
            assertEquals(last, router.access.value)
        }
    }

    @Test
    fun p99AFailedFirstAskIsMadeAgainSoon() = p99Asks(answer = { n, _ -> if (n == 1) p99Cut() else standIn.feature("requests_ready") }) { router, _, asks ->
        withTimeout(5_000) { router.access.first { it.reachable } }
        assertEquals(2, asks.size)
        assertTrue("not at once: ${asks[1] - asks[0]} ms", asks[1] - asks[0] >= 150)
        kotlinx.coroutines.delay(700)
        assertEquals("an answer is kept for the ordinary time", 2, asks.size)
    }

    /** The session (here the screen) is not usable for an instant as the answer comes, and nothing says so after. */
    @Test
    fun p99AnAnswerDroppedAsItCameIsAskedForAgainSoon() = p99Asks(answer = { n, awake ->
        if (n == 1) { awake.set(false); kotlin.concurrent.thread { Thread.sleep(100); awake.set(true) } }
        standIn.feature("requests_ready")
    }) { router, _, asks ->
        withTimeout(5_000) { router.access.first { it.reachable } }
        assertEquals(2, asks.size)
        assertTrue("not at once: ${asks[1] - asks[0]} ms", asks[1] - asks[0] >= 150)
    }

    /** The Requests page opened while the first ask is out: it is given up, and made again soon. */
    @Test
    fun p99AnAskOvertakenIsMadeAgainSoon() {
        val out = CountDownLatch(1); val go = CountDownLatch(1)
        p99Asks(answer = { n, _ -> if (n == 1) { out.countDown(); go.await(10, TimeUnit.SECONDS) }; standIn.feature("requests_ready") }) { router, _, asks ->
            assertTrue(withContext(Dispatchers.IO) { out.await(10, TimeUnit.SECONDS) })
            router.requestsPage.value = true
            try { withTimeout(5_000) { router.access.first { it.reachable } } } finally { go.countDown() }
            assertEquals(2, asks.size)
            assertTrue("not at once: ${asks[1] - asks[0]} ms", asks[1] - asks[0] >= 150)
        }
    }

    /** (Waits over a second: core itself leaves a second between its checks of a server that failed a call.) */
    @Test
    fun p99AsksThatKeepFailingGoFurtherApartAndThenToTheOrdinaryRhythm() = p99Asks(listOf(1_200, 1_700, 2_200), interval = 6_000, answer = { _, _ -> p99Cut() }) { _, _, asks ->
        withTimeout(40_000) { while (asks.size < 5) kotlinx.coroutines.delay(10) }
        val gaps = asks.zipWithNext { a, b -> b - a }
        // (Timed at the server: on a busy machine one ask takes longer to get there than the next. AsksTest has the exact times.)
        listOf(1_200, 1_700, 2_200, 6_000).zip(gaps) { least, gap -> assertTrue("$gaps", gap >= least - 400) }
        assertTrue("sooner than the ordinary rhythm: $gaps", gaps.take(3).all { it < 5_500 })
    }

    /** "Not available" is an answer, whether Requests is switched off or the server can't reach Lidarr. */
    @Test
    fun p99AnAnswerOfNotAvailableIsKeptForTheOrdinaryTime() {
        for (kind in listOf("requests_away", "requests_unconfigured")) p99Asks(answer = { _, _ -> standIn.feature(kind) }) { router, _, asks ->
            withTimeout(5_000) { router.access.first { it.observation != null } }
            kotlinx.coroutines.delay(1_200)
            assertEquals(kind, 1, asks.size)
        }
    }

    @Test
    fun p99NothingIsAskedAgainWhileTheAppIsAway() = p99Asks(answer = { n, _ -> if (n == 1) p99Cut() else standIn.feature("requests_ready") }) { router, front, asks ->
        withTimeout(5_000) { router.access.first { it.observation == "unavailable" } }
        front.value = false
        kotlinx.coroutines.delay(800)
        assertEquals(1, asks.size)
        front.value = true
        withTimeout(5_000) { router.access.first { it.reachable } }
        assertEquals(2, asks.size)
    }

    @Test
    fun historyLifeChangeKeepsRequestsVisibleWhileTheSavedSessionIsBetweenLives() = runBlocking {
        val holdNextKeep = java.util.concurrent.atomic.AtomicBoolean()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val graph = plainGraph(beforeSeal = {
            if (holdNextKeep.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        })
        standIn.signIn(app)
        val nexus = graph.nexus!!
        nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        until { graph.recording.scope() }
        val away = java.util.concurrent.atomic.AtomicBoolean()
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/requests" -> if (away.get()) standIn.feature("requests_away", life = 2)
                    else standIn.feature("requests_ready")
                "/nexus/api/events/stats" -> standIn.feature("stats")
                "/nexus/api/grant" -> standIn.feature("granted")
                "/nexus/api/delete-listening-data" -> {
                    away.set(true)
                    holdNextKeep.set(true)
                    standIn.feature("signed_out", life = 2)
                }
                else -> standIn.there(request)
            }
        }
        val scope = until { nexus.appSession.value?.scope }
        val person = requireNotNull(scope.person)
        val router = graph.requestsRouter
        graph.resumed.value = true
        val endpoint = until { router.forPerson(person) }
        val deleted = async(Dispatchers.Default) { nexus.listening.delete(scope, PASSWORD) }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertNull(nexus.appSession.value)
            assertFalse(endpoint.active())
            withTimeout(3_000) { router.access.first { it.scope?.life == JsonPrimitive(2) } }
            assertTrue(router.visibleTo(person))
            assertNull(router.forPerson(person))
        } finally {
            release.countDown()
        }
        assertTrue(deleted.await() is ListeningResult.Done)
        withTimeout(10_000) { router.access.first { it.observation == "unavailable" } }
        assertTrue(router.visibleTo(person))
        nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        withTimeout(10_000) { router.access.first { it.scope == null } }
        assertFalse(router.visibleTo(person))
    }

    @Test
    fun todayIsPrefetchedOnlyForAForegroundSignIn() {
        val reads = AtomicInteger()
        val summaryCalls = AtomicInteger()
        val summaryAtLife2 = AtomicInteger()
        val life = AtomicInteger(1)
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> standIn.feature("hello_overview")
                "/nexus/api/events/send" -> {
                    val events = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("events") as kotlinx.serialization.json.JsonArray
                    standIn.feature("events_taken", life = life.get().toLong(), ids = events.map { (it.jsonObject.getValue("id") as JsonPrimitive).content })
                }
                "/nexus/api/events/overview" -> {
                    reads.incrementAndGet()
                    standIn.feature("overview", life = life.get().toLong())
                }
                "/nexus/api/events/stats" -> {
                    summaryCalls.incrementAndGet()
                    val currentLife = life.get().toLong()
                    if (currentLife == 2L) summaryAtLife2.incrementAndGet()
                    standIn.feature("stats", life = currentLife)
                }
                "/nexus/api/grant" -> standIn.feature("granted")
                "/nexus/api/delete-listening-data" -> {
                    life.set(2)
                    standIn.feature("signed_out", life = 2)
                }
                else -> standIn.there(request)
            }
        }

        // Negative case 1: a fresh background sign-in (resumed == false) must NOT prefetch Today.
        val bgGraph = plainGraph()
        bgGraph.resumed.value = false
        standIn.account = 71
        standIn.signIn(app)
        val bgDriver = bgGraph.nexus!!
        clockRunning { until { bgDriver.appSession.value?.takeIf { it.statsOverview && it.verified }?.scope } }
        accountNetworkTurn(bgDriver)
        until { Unit.takeIf { bgGraph.http.dispatcher.runningCallsCount() == 0 && bgGraph.http.dispatcher.queuedCallsCount() == 0 } }
        Thread.sleep(250)
        assertEquals("Background sign-in must not prefetch overview", 0, reads.get())
        assertEquals("Background sign-in must not prefetch summary", 0, summaryCalls.get())
        bgDriver.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        shown(bgDriver) { it.screen == "sign_in" }
        until { Unit.takeIf { bgGraph.session.state.value == SessionState.SignedOut } }
        var nextNoteTurn = System.nanoTime()
        until {
            val retired = bgGraph.nexusKept.load()?.notes?.isEmpty() == true
            if (!retired && System.nanoTime() >= nextNoteTurn) {
                nextNoteTurn = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_000)
                accountNetworkTurn(bgDriver)
            }
            Unit.takeIf { retired }
        }

        // Positive case: a fresh foreground sign-in (resumed == true) DOES prefetch Today.
        val graph = plainGraph()
        graph.resumed.value = true
        standIn.account = 72
        standIn.signIn(app)
        val driver = graph.nexus!!
        // Core's own check of the answer's origin runs on the line clock (921a9fd), which a test
        // must move as a phone's does.
        val original = clockRunning { until { driver.appSession.value?.takeIf { it.statsOverview && it.verified }?.scope } }
        clockRunning { until { Unit.takeIf { reads.get() == 1 } } }
        driver.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        until { graph.recording.scope() }
        assertEquals(1, reads.get())
        accountNetworkTurn(driver)
        val deletion = runBlocking { driver.listening.delete(original, PASSWORD) }
        assertTrue("Could not finish the fixture's deletion: $deletion", deletion is ListeningResult.Done)

        // Negative case 2: restoring an existing session (even with resumed == true and no retained
        // prefetch owner, since retiring `graph` retired its prefetch-only owner) must NOT prefetch.
        val restored = plainGraph()
        restored.resumed.value = true
        val restoredDriver = nexus(restored)
        val newScope = until { restoredDriver.appSession.value?.takeIf { it.statsOverview && it.verified }?.scope }
        accountNetworkTurn(restoredDriver)
        until { Unit.takeIf { restored.http.dispatcher.runningCallsCount() == 0 && restored.http.dispatcher.queuedCallsCount() == 0 } }
        Thread.sleep(250)
        assertEquals("Session restore must not prefetch overview", 1, reads.get())
        assertEquals("Session restore must not prefetch summary at life 2", 0, summaryAtLife2.get())
        assertEquals(JsonPrimitive(2), newScope.life)

        // Opening Your stats explicitly after restore fetches Summary at life 2 and Today's overview.
        val summaryBeforeOpen = summaryAtLife2.get()
        restoredDriver.listening.open(0)
        val afterRestore = clockRunning { withTimeout(30_000) { restoredDriver.listening.state.first { it.period == 0 && it.status == "ready" && it.view != null } } }
        assertNotNull("Could not read today's overview after the restore", afterRestore.view)
        assertTrue("Expected Summary (/nexus/api/events/stats) at life 2 after restore", summaryAtLife2.get() > summaryBeforeOpen)
        assertEquals(2, reads.get())
    }

    @Test
    fun signInPressedWhileSignOutNoteIsWaitingCompletesOnceClockRuns() {
        val first = plainGraph()
        standIn.account = 73
        standIn.signIn(app)
        val firstDriver = first.nexus!!
        // Sign out while the backend is unreachable so the durable sign-out note stays waiting on disk.
        standIn.backendThere = false
        firstDriver.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        shown(firstDriver) { it.screen == "sign_in" }
        until { Unit.takeIf { first.session.state.value == SessionState.SignedOut } }
        assertTrue(
            "Sign-out note must remain waiting on disk before restart",
            first.nexusKept.load()?.notes?.isNotEmpty() == true,
        )

        // Hold POST /nexus/api/signout at the stand-in until AFTER sign-in is pressed, so the
        // durable sign-out note is guaranteed to still be waiting at the moment of the press.
        val signOutHeld = CountDownLatch(1)
        val releaseSignOut = CountDownLatch(1)
        val holdOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/signout" && holdOnce.compareAndSet(true, false)) {
                signOutHeld.countDown()
                releaseSignOut.await(10, TimeUnit.SECONDS)
            }
            standIn.there(request)
        }
        try {
            val before = standIn.asked.size
            val second = plainGraph()
            standIn.account = 74
            val secondDriver = nexus(second)
            assertTrue("Waiting sign-out note must arrive and hold on wire before sign-in press", signOutHeld.await(10, TimeUnit.SECONDS))

            // Press sign-in while POST /nexus/api/signout is still held on the wire.
            press(secondDriver)
            shown(secondDriver) { it.screen == "sign_in" && it.signIn.state == "working" }

            // Release the waiting sign-out note and advance the clock so the sign-in completes.
            releaseSignOut.countDown()
            val signedIn = clockRunning {
                until { second.session.state.value as? SessionState.SignedIn }
            }
            assertNotNull("Second sign-in must reach SignedIn once clock runs", signedIn)
            val sent = standIn.asked.drop(before)
            val signOutAt = sent.indexOf("POST /nexus/api/signout")
            val signInAt = sent.indexOf("POST /nexus/api/signin")
            assertTrue("Expected POST /nexus/api/signout before POST /nexus/api/signin; saw $sent", signOutAt >= 0 && signInAt > signOutAt)
        } finally {
            releaseSignOut.countDown()
        }
    }

    @Test
    fun firstVersionTwoNoticeBlocksCaptureEvenWithAnAcknowledgementForAnotherOwner() {
        File(app.noBackupFilesDir, "nexus-notices-seen.json").writeText("""[
            {"backend_id":"${BackendStandIn.BACKEND_ID}","account":8},
            {"backend_id":"${"03".repeat(16)}","account":7,"version":1}
        ]""")
        val graph = plainGraph()
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/hello") standIn.feature("hello_recording_2")
            else standIn.there(request)
        }
        standIn.signIn(app)
        val driver = graph.nexus!!
        shown(driver) { it.notice != null }
        assertEquals(JsonPrimitive(2), graph.nexusKept.load()?.saved?.get("notice_version"))
        val play = noticePlay()
        assertNull(graph.recording.scope())
        assertNull(graph.recording.capture(play))
        driver.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        shown(driver) { it.screen == "signed_in" && it.notice == null }
        assertNotNull(graph.recording.capture(play))
    }

    @Test
    fun aVersionOneNoticeStillWaitingForOkDoesNotPermitRecordingAfterTheServerUpgrades() {
        val graph = plainGraph()
        standIn.signIn(app)
        shown(graph.nexus!!) { it.notice != null }
        assertNull(graph.recording.capture(noticePlay()))
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/hello") standIn.feature("hello_recording_2")
            else standIn.there(request)
        }
        val upgraded = plainGraph()
        shown(nexus(upgraded)) { it.notice?.contains("genres") == true }
        assertNull(upgraded.recording.capture(noticePlay()))
    }

    private fun noticePlay() = Listening.Start(
        org.medianexus.music.net.Song(id = "sample", title = "Fixture song", genre = "Rock"),
        PlayOrigin.from("queue"), PlayBegan.HERE, PlaySound.STREAM, 0,
    )

    @Test
    fun verifiedVersionTwoNoticeUpgradesAnUnversionedAcknowledgementAndSurvivesRestart() {
        val graph = plainGraph()
        standIn.signIn(app)
        graph.nexus!!.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        shown(graph.nexus!!) { it.screen == "signed_in" && it.notice == null }
        val notices = File(app.noBackupFilesDir, "nexus-notices-seen.json")
        assertTrue(notices.isFile)
        notices.writeText("""[{"backend_id":"${BackendStandIn.BACKEND_ID}","account":7}]""")
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/hello") standIn.feature("hello_recording_2")
            else standIn.there(request)
        }
        val upgraded = plainGraph()
        val driver = nexus(upgraded)
        val notice = shown(driver) { it.notice?.contains("genres") == true }.notice
        assertNotNull(upgraded.recording.capture(noticePlay()))
        val stillWaiting = nexus(plainGraph())
        assertEquals(notice, shown(stillWaiting) { it.notice?.contains("genres") == true }.notice)
        stillWaiting.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        shown(stillWaiting) { it.screen == "signed_in" && it.notice == null }
        assertEquals(setOf(JsonPrimitive(1), JsonPrimitive(2)),
            app.graph.nexusKept.noticesSeen().map { it.jsonObject["version"] }.toSet())
        val restarted = nexus(plainGraph())
        until { restarted.appSession.value?.takeIf { it.verified } }
        assertNull(shown(restarted) { it.screen == "signed_in" }.notice)
    }

    @Test
    fun versionThreeKeepsTheAcknowledgedGenreScopeAcrossOfflineRestart() {
        val original = plainGraph()
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/hello") standIn.feature("hello_recording_2")
            else standIn.there(request)
        }
        standIn.signIn(app)
        val before = original.nexus!!
        shown(before) { it.notice != null }
        before.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        shown(before) { it.screen == "signed_in" && it.notice == null }
        assertFalse(before.recordingWords.value.orEmpty().contains("When your account is removed"))

        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/hello") standIn.feature("hello_recording_3")
            else standIn.there(request)
        }
        val upgraded = plainGraph()
        val during = nexus(upgraded)
        val newWords = shown(during) { it.notice?.contains("When your account is removed") == true }.notice
        assertEquals(newWords, during.recordingWords.value)
        assertEquals(JsonPrimitive(2), upgraded.nexusKept.load()?.saved?.get("prior_notice_version"))
        assertNotNull(upgraded.recording.capture(noticePlay()))

        val restarted = plainGraph()
        restarted.settings.update { it.copy(offline = true) }
        val offline = nexus(restarted)
        assertEquals(newWords, shown(offline) { it.notice != null }.notice)
        assertEquals(newWords, offline.recordingWords.value)
        assertNotNull(restarted.recording.capture(noticePlay()))

        offline.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        shown(offline) { it.screen == "signed_in" && it.notice == null }
        assertNotNull(restarted.recording.capture(noticePlay()))
        assertEquals(setOf(JsonPrimitive(2), JsonPrimitive(3)),
            restarted.nexusKept.noticesSeen().map { it.jsonObject["version"] }.toSet())

        val reopening = nexus(plainGraph())
        assertNull(shown(reopening) { it.screen == "signed_in" }.notice)
        assertEquals(newWords, reopening.recordingWords.value)
    }

    @Test
    fun firstVersionThreeNoticeRecordsNothingBeforeOk() {
        val graph = plainGraph()
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/hello") standIn.feature("hello_recording_3")
            else standIn.there(request)
        }
        standIn.signIn(app)
        val driver = graph.nexus!!
        shown(driver) { it.notice?.contains("When your account is removed") == true }
        assertNull(graph.recording.capture(noticePlay()))
        driver.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        shown(driver) { it.screen == "signed_in" && it.notice == null }
        assertNotNull(graph.recording.capture(noticePlay()))
    }

    @Test
    fun statsProjectsGenreRanksWhenTheServerHasThem() {
        val graph = plainGraph()
        val withGenres = java.util.concurrent.atomic.AtomicBoolean(true)
        val change = java.util.concurrent.atomic.AtomicLong(1L)
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> standIn.feature("hello_overview")
                "/nexus/api/events/stats" -> standIn.feature("stats", change = change.get())
                "/nexus/api/events/overview" -> standIn.feature(if (withGenres.get()) "overview_genres" else "overview", change = change.get())
                else -> standIn.there(request)
            }
        }
        standIn.signIn(app)
        val driver = graph.nexus!!
        until { driver.appSession.value?.takeIf { it.verified && it.statsOverview }?.scope }
        driver.listening.open(0)
        val tagged = runBlocking { withTimeout(30_000) { driver.listening.state.first { it.period == 0 && it.status == "ready" && it.view != null } } }
        val genres = tagged.view!!.sections.filterIsInstance<org.medianexus.music.ui.stats.StatsSection.Shelf>()
            .firstOrNull { it.kind == org.medianexus.music.ui.parts.CardKind.GENRE }?.rows.orEmpty()
        assertEquals(1, genres.size)
        assertEquals("Fixture genre", genres[0].name)
        assertEquals("Fixture genre", genres[0].openId)
        assertEquals("2 starts", genres[0].starts)

        withGenres.set(false)
        change.incrementAndGet()
        driver.listening.refresh(force = true)
        val old = runBlocking {
            withTimeout(30_000) {
                driver.listening.state.first { s ->
                    s.period == 0 && s.status == "ready" && s.view != null &&
                        s.view.sections.none { it is org.medianexus.music.ui.stats.StatsSection.Shelf && it.kind == org.medianexus.music.ui.parts.CardKind.GENRE }
                }
            }
        }
        assertTrue(old.view!!.sections.none { it is org.medianexus.music.ui.stats.StatsSection.Shelf && it.kind == org.medianexus.music.ui.parts.CardKind.GENRE })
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
        org.junit.Assert.assertThrows(CoreException::class.java) {
            Core.nexusStats(buildJsonObject { put("step", "no_such_step") })
        }
        val error = ListeningResult.Error("Your Nexus server couldn't complete this action. Try again.")
        runBlocking {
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
                    "queue" -> standIn.feature("requests_queue_empty")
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
        graph.resumed.value = true
        graph.requestsRouter.refresh()
        val route = until { graph.requestsRouter.access.value.endpoint?.takeIf { it.active() } }
        val dir = java.nio.file.Files.createTempDirectory("nexus-batch-restart").toFile()
        try {
            runBlocking {
                val first = ServerBatch(dir, activeWaitMs = 20, finishPauseMs = 20, errorWaitMs = 5_000)
                val target = org.medianexus.music.requests.EndpointQueueTarget(route)
                assertNull(first.submit(target, "First Artist | First Album | First Song", true))
                val run1 = launch(Dispatchers.IO) { first.follow(target) }
                until { Unit.takeIf { begins.size == 1 && first.state.value.notice.isNotEmpty() } }
                run1.cancel()
                assertEquals(1, begins.size)
                // The failed exchange retired the previous origin confirmation.
                accountNetworkTurn(graph.nexus!!)
                // Reopen after restart AND submit a second list: the first replays its exact request id,
                // and the second is also sent (neither refused nor lost).
                val reopened = ServerBatch(dir, activeWaitMs = 20, finishPauseMs = 20, errorWaitMs = 50)
                assertNull(reopened.show(route, "Other Artist | Other Album | Other Song", false))
                assertEquals(3, begins.size)
                assertEquals(begins[0], begins[1])
                // The stand-in returns the same job number for both. Only its unread result remains.
                val result = reopened.state.value
                val folder = dir.listFiles()!!.single()
                assertTrue(folder.name.startsWith("nexus-requests-results-"))
                assertEquals("${result.job}.json", folder.listFiles()!!.single().name)
                reopened.seen(result)
                assertEquals(emptyList<File>(), dir.listFiles()?.toList().orEmpty())
                // RequestsPages.submitBatch must return null on valid submit (not fall through to unavailable).
                val person = checkNotNull(route.scope.person)
                val pagesJob = kotlinx.coroutines.SupervisorJob()
                val pages = org.medianexus.music.requests.RequestsPages(
                    graph.requestsRouter, person, null, kotlinx.coroutines.CoroutineScope(pagesJob), dir,
                    kotlinx.coroutines.flow.MutableStateFlow(org.medianexus.music.core.LibraryLists(emptyList(), emptyList(), emptyList())),
                    { emptyList() }, { emptyList() },
                )
                try {
                    assertNull(pages.submitBatch("First Artist | First Album | First Song", true))
                    assertNotNull(pages.submitBatch("bad line", true))
                } finally {
                    pages.close()
                    pagesJob.cancel()
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p96Fix1FollowBatchesDeliversRefusalToPageAndDiagnosticsWithOtherListSaved() {
        val graph = plainGraph()
        standIn.signIn(app)
        until { graph.nexus!!.appSession.value?.takeIf { it.verified } }
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else {
                val call = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("call").jsonObject
                when (call.getValue("ask").jsonPrimitive.content) {
                    "status" -> standIn.feature("requests_ready")
                    "queue" -> standIn.feature("requests_queue_empty")
                    "begin" -> standIn.feature("requests_denied")
                    "after" -> standIn.feature("batch_working")
                    "batch_lines" -> standIn.feature("batch_lines")
                    else -> error("unexpected batch call ${call["ask"]}")
                }
            }
        }
        graph.resumed.value = true
        graph.requestsRouter.refresh()
        val route = until { graph.requestsRouter.access.value.endpoint?.takeIf { it.active() } }
        val dir = java.nio.file.Files.createTempDirectory("nexus-p96-fix1-pages").toFile()
        val pagesJob = kotlinx.coroutines.SupervisorJob()
        try {
            val restore = (route.scope.wire["restore"] as JsonPrimitive).content
            val session = route.scope.wire["session"] as JsonPrimitive
            val savedFile = File(dir, "nexus-requests-batches-$restore.json")
            savedFile.writeText("""[{"request":1,"session":$session,"singles":false,"lines":[{"artist":"A","album":"B","song":"S1"}],"job":9}]""")
            val diag = CopyOnWriteArrayList<String>()
            val pageErrors = CopyOnWriteArrayList<String>()
            val pages = org.medianexus.music.requests.RequestsPages(
                graph.requestsRouter, checkNotNull(route.scope.person), null, kotlinx.coroutines.CoroutineScope(pagesJob), dir,
                kotlinx.coroutines.flow.MutableStateFlow(org.medianexus.music.core.LibraryLists(emptyList(), emptyList(), emptyList())),
                { emptyList() }, { emptyList() }, note = { diag += it },
            )
            try {
                runBlocking {
                    assertNull(pages.submitBatch("Other Artist | Other Album | Other Song", false))
                    val follower = launch(Dispatchers.IO) { pages.followBatches { pageErrors += it } }
                    until { Unit.takeIf { diag.isNotEmpty() } }
                    kotlinx.coroutines.delay(100)
                    follower.cancel()
                }
                assertTrue("diagnostics note received refusal: $diag", diag.isNotEmpty())
                assertEquals("page error callback must receive the same refusal sentence", diag.toList(), pageErrors.toList())
                assertTrue("existing working list stays saved on disk", savedFile.exists() && savedFile.readText().contains("\"job\":9"))
            } finally {
                pages.close()
            }
        } finally {
            pagesJob.cancel()
            dir.deleteRecursively()
        }
    }

    /**
     * P92: drives this phone's saved list (written exactly as 0.9.14 / d8b06e57 writes it) through the
     * stand-in server. [after] and [lines] answer the n-th (from 1) "after" and "batch_lines" asks;
     * [resolves] counts "resolve_batch_line" sends, each answered as [resolved]. Gives the shown view,
     * what show() said, and the saved file's text after.
     */
    private fun p92Batch(
        resolutions: String,
        resolves: AtomicInteger = AtomicInteger(),
        resolved: String = "batch_late",
        after: (Int) -> String = { "batch_done" },
        lines: (Int) -> String = { "batch_lines_ended" },
        watch: (ServerBatch.View) -> Unit = {},
        notes: (String) -> Unit = {},
    ): Triple<ServerBatch.View, String?, String> {
        val graph = plainGraph()
        standIn.signIn(app)
        until { graph.nexus!!.appSession.value?.takeIf { it.verified } }
        val (afters, reads) = AtomicInteger() to AtomicInteger()
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else {
                val call = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("call").jsonObject
                when (call.getValue("ask").jsonPrimitive.content) {
                    "status" -> standIn.feature("requests_ready")
                    "queue" -> standIn.feature("requests_queue_empty")
                    "after" -> standIn.feature(after(afters.incrementAndGet()))
                    "batch_lines" -> standIn.feature(lines(reads.incrementAndGet()))
                    "resolve_batch_line" -> { resolves.incrementAndGet(); standIn.feature(resolved) }
                    else -> error("unexpected batch call")
                }
            }
        }
        graph.resumed.value = true
        graph.requestsRouter.refresh()
        val route = until { graph.requestsRouter.access.value.endpoint?.takeIf { it.active() } }
        val dir = java.nio.file.Files.createTempDirectory("nexus-batch-p92").toFile()
        try {
            val restore = route.scope.wire.getValue("restore").jsonPrimitive.content
            val file = File(dir, "nexus-requests-batch-$restore.json")
            val songs = (0..3).joinToString(",") { """{"artist":"Wren Hollow","album":"","song":"S$it"}""" }
            file.writeText("""{"request":4242,"session":${route.scope.wire.getValue("session")},"singles":false,"lines":[$songs],"job":9,"resolutions":$resolutions}""")
            var kept = file.readText()
            val prevAnswer = checkNotNull(standIn.answer)
            val notesFile = File(dir, "nexus-requests-batch-notes-$restore.json")
            standIn.answer = { request ->
                if (file.exists()) kept = file.readText()
                if (notesFile.exists()) notes(notesFile.readText())
                prevAnswer(request)
            }
            val batch = ServerBatch(dir, activeWaitMs = 20, finishPauseMs = 20)
            val said = runBlocking {
                val watching = launch(Dispatchers.Unconfined) { batch.state.collect { watch(it) } }
                batch.show(route, null, false).also { watching.cancel() }
            }
            return Triple(batch.state.value, said, kept)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p92LinesMissedWhileThePhoneWasAwayReadSoAndTheFinishedListSaysRequestAgain() {
        // Line 0 never looked up, line 1 cut off: missed. Line 2 answered: not found. Line 3 sent but
        // never confirmed (P98, C83: not called "not found", it may never have arrived). The server
        // ended all four as not found.
        val (view, said, _) = p92Batch("""{"1":"Started","2":"Accepted","3":{"Ready":{"release":null,"sends":2}}}""")
        assertNull(said)
        assertEquals(listOf(
            "S0: Wren Hollow · Missed while this phone was away",
            "S1: Wren Hollow · Missed while this phone was away",
            "S2: Wren Hollow · Couldn't find a release",
            "S3: Wren Hollow · Look-up couldn't be confirmed",
        ), view.rows.map { "${it.title}: ${it.detail}" })
        assertEquals("The request batch has finished.\nRequest the batch again to finish the songs that were missed or couldn't be confirmed.", view.notice)
    }

    @Test
    fun p92SongsTrulyNotFoundKeepTodaysWordsAndNoHint() {
        val (view, said, _) = p92Batch("""{"0":"Accepted","1":"Accepted","2":"Accepted","3":"Accepted"}""")
        assertNull(said)
        assertEquals(List(4) { "S$it: Wren Hollow · Couldn't find a release" }, view.rows.map { "${it.title}: ${it.detail}" })
        assertEquals("The request batch has finished.", view.notice)
    }

    /** P94 (C79): the block names the list its lines are of, as working and once finished, so
     *  the page can leave just that list out of "In progress". */
    @Test
    fun p94TheBlockNamesTheListItShowsWorkingAndFinished() {
        val seen = java.util.concurrent.CopyOnWriteArrayList<ServerBatch.View>()
        val (view, said, _) = p92Batch(
            """{"0":"Accepted","1":"Accepted","2":"Accepted","3":"Accepted"}""",
            after = { if (it <= 1) "batch_working" else "batch_done" },
            lines = { if (it <= 1) "batch_lines_open" else "batch_lines_ended" },
            watch = { seen += it },
        )
        assertNull(said)
        val working = seen.filter { it.working && it.rows.isNotEmpty() }
        assertTrue("a working view with lines was shown: $seen", working.isNotEmpty())
        assertEquals("each working view names list 9", working.map { JsonPrimitive(9) }, working.map { it.job })
        assertEquals("the finished view names list 9", JsonPrimitive(9), view.job)
        assertEquals("The request batch has finished.", view.notice)
    }

    @Test
    fun p92AReplyRefusedAsLateIsKeptAsLateNeverSentAgainAndReadsMissed() {
        // Line 0's answer was written but never confirmed; on the way back the phone sends it again,
        // and the server refuses it (the line had already closed). Two more rounds of work follow.
        // (P98, C83: kept as "Accepted", which 0.9.14 reads, its note saying missed in a file apart.)
        val resolves = AtomicInteger()
        var notes = ""
        val (view, said, kept) = p92Batch(
            """{"0":{"Ready":{"release":null,"sends":1}},"1":"Accepted","2":"Accepted","3":"Accepted"}""", resolves,
            after = { if (it <= 2) "batch_working" else "batch_done" },
            lines = { if (it <= 2) "batch_lines_open" else "batch_lines_ended" },
            notes = { notes = it },
        )
        assertNull(said)
        assertEquals(1, resolves.get())
        assertEquals("Accepted", Json.parseToJsonElement(kept).jsonObject.getValue("resolutions").jsonObject.getValue("0").jsonPrimitive.content)
        assertTrue(notes, Json.parseToJsonElement(notes).jsonObject.values.single().jsonObject.getValue("0").jsonObject.getValue("missed").jsonPrimitive.content == "true")
        assertEquals("S0: Wren Hollow · Missed while this phone was away", view.rows.first().let { "${it.title}: ${it.detail}" })
        assertTrue(view.notice, view.notice.endsWith("\nRequest the batch again to finish the songs that were missed."))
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

    private fun <T : Any> until(what: () -> T?): T {
        val asked = Throwable("until was asked here")
        try { return untilFound(what) } catch (e: TimeoutCancellationException) { throw AssertionError("Not found in 30 s", asked) }
    }

    private fun <T : Any> untilFound(what: () -> T?): T = runBlocking {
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
        retire(app.graph)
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
