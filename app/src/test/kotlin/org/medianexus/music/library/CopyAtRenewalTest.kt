package org.medianexus.music.library

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.AccountGraph
import org.medianexus.music.AccountWiring
import org.medianexus.music.Reach
import org.medianexus.music.closeAndJoin
import org.medianexus.music.net.Handed
import org.medianexus.music.net.OfflineSwitch
import org.medianexus.music.net.Subsonic
import org.medianexus.music.store.Account
import org.medianexus.music.store.AccountDirs
import org.medianexus.music.store.Settings

/**
 * P94: the copy of the library is checked when a music sign-in is accepted after a refusal
 * (the login renewed), once, rather than at the next five minutes: Search asks the server until
 * the copy is whole. Never offline, and never beside a check already running.
 */
class CopyAtRenewalTest {
    /** No test here may wait for ever. */
    @get:Rule val limit: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    @get:Rule val folder = TemporaryFolder()

    private suspend fun until(what: String, check: () -> Boolean) {
        repeat(400) {
            if (check()) return
            delay(25)
        }
        error("never: $what")
    }

    /** Each check of the copy begins by asking the server how its library stands. */
    private val checks = AtomicInteger()
    /** While set, the server holds its answer to that question until the latch opens. */
    private val hold = AtomicReference<CountDownLatch?>(null)

    private fun withAccount(reach: MutableStateFlow<Reach>, test: suspend (AccountGraph, Subsonic) -> Unit) = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                val body = if ("getScanStatus" in request.url.encodedPath) {
                    checks.incrementAndGet()
                    hold.get()?.await(20, TimeUnit.SECONDS)
                    ""","scanStatus":{"scanning":false,"count":0}"""
                } else ""
                return MockResponse.Builder().code(200).setHeader("Content-Type", "application/json")
                    .body("""{"subsonic-response":{"status":"ok","version":"1.16.1"$body}}""").build()
            }
        }
        server.start()
        val api = Subsonic(server.url("/").toString(), "tester", "pass", OkHttpClient(), OfflineSwitch())
        val dirs = AccountDirs(folder.newFolder("data"), folder.newFolder("cache"))
        val account = AccountGraph(
            Account(api.server, api.username, "key", dirs), api, Dispatchers.IO,
            AccountWiring(MutableStateFlow(Settings()), reach, {}),
        )
        try {
            // The check at start fetches the (empty) library; then it is whole, and a check asks once.
            until("the copy at start") { account.copy.ready?.complete == true }
            delay(300)
            test(account, api)
        } finally {
            hold.get()?.countDown()
            account.closeAndJoin()
            server.close()
        }
    }

    private var renewals = 0

    /** The music server refuses the sign-in in use, and the Nexus server hands a new one. */
    private fun refusedThenAccepted(api: Subsonic) {
        assertTrue(api.login.refuse(api.login.now))
        renewals++
        api.login.renew(Handed("s$renewals".repeat(8), "t$renewals".repeat(16), "$renewals"))
        assertEquals(renewals.toLong(), api.login.renewals.value)
    }

    @Test
    fun anAcceptedSignInAfterARefusalChecksTheCopyOnceAtOnce() = withAccount(MutableStateFlow(Reach())) { _, api ->
        val before = checks.get()
        refusedThenAccepted(api)
        until("a check at the acceptance") { checks.get() == before + 1 }
        delay(500)
        assertEquals("once per acceptance", before + 1, checks.get())
        // A second refusal and acceptance: once more.
        refusedThenAccepted(api)
        until("a check at the second acceptance") { checks.get() == before + 2 }
        delay(500)
        assertEquals(before + 2, checks.get())
    }

    @Test
    fun aNewSignInWithNoRefusalBeforeChecksNothing() = withAccount(MutableStateFlow(Reach())) { _, api ->
        val before = checks.get()
        api.login.renew(Handed("n".repeat(8), "m".repeat(16), "7"))
        assertEquals(0L, api.login.renewals.value)
        delay(500)
        assertEquals(before, checks.get())
    }

    @Test
    fun offlineAnAcceptanceChecksNothing() {
        val reach = MutableStateFlow(Reach())
        withAccount(reach) { _, api ->
            reach.value = Reach(manual = true)
            delay(100)
            val before = checks.get()
            refusedThenAccepted(api)
            delay(500)
            assertEquals("nothing asked of the server offline", before, checks.get())
        }
    }

    @Test
    fun anAcceptanceBesideACheckAlreadyRunningStartsNoSecond() = withAccount(MutableStateFlow(Reach())) { account, api ->
        val before = checks.get()
        val latch = CountDownLatch(1)
        hold.set(latch)
        val running = account.scope.async(Dispatchers.IO) { account.copy.check() }
        until("the running check to ask") { checks.get() == before + 1 }
        refusedThenAccepted(api)
        delay(500)
        hold.set(null)
        latch.countDown()
        running.await()
        delay(500)
        assertEquals("only the check that was running", before + 1, checks.get())
    }
}
