package org.medianexus.music.nexus

import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.Graph
import org.medianexus.music.graph
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * P95, through the shared core pinned (C80), end to end: a music login the music server really
 * refuses, and a Nexus server with no newer one. "Try again" asks core for its one check now
 * (`check_music_now`): core sends it only under its own limit (30 s since the refusal or the
 * last answer, none out), and the phone shows it working until it is answered; when core sends
 * none, the toast says it just checked and nothing goes to the music server. Core's notice
 * comes on only once its own check was refused, and is told as a toast once, in front.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class CheckMusicNowTest {
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()

        const val NO_NEWER = "Your music server turned down your sign-in, and your Nexus server has no newer one. Ask whoever runs your server. What's downloaded plays meanwhile."
        const val JUST_CHECKED = "Just checked. Checking again by itself."
        const val OFFLINE = "Offline mode: only downloaded songs will play"
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val listening = CoroutineScope(Dispatchers.Default)

    @Before
    fun start() {
        standIn.start()
        // The Nexus server is there throughout, and hands the same music login when asked.
        standIn.answer = { standIn.there(it) }
        runBlocking { app.graph.session.restored() }
    }

    @After
    fun stop() {
        listening.coroutineContext[Job]?.cancel()
        try {
            val graph = app.graph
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
        } finally {
            standIn.stop()
        }
    }

    private fun pings() = standIn.asked.count { it.contains("/rest/ping") }

    private fun press(nexus: Nexus): Boolean = runBlocking {
        val sent = CompletableDeferred<Boolean>()
        nexus.checkMusicNow { sent.complete(it) }
        withTimeout(10_000) { sent.await() }
    }

    private fun <T : Any> waitFor(what: String, get: () -> T?): T = runBlocking {
        var got: T? = null
        try {
            withTimeout(15_000) { while (get().also { got = it } == null) delay(10) }
            got!!
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("waited for $what; shown ${app.graph.nexus?.shown?.value?.music}/${app.graph.nexus?.shown?.value?.musicNeedsAttention}; failure ${Nexus.lastFailure}", e)
        }
    }

    /** Signed in; then the music server refuses the login, and the Nexus server has no newer. */
    private fun refused(): Pair<Graph, Nexus> {
        standIn.signIn(app)
        val graph = app.graph
        val nexus = graph.nexus!!
        standIn.refusesEveryLogin = true
        runBlocking { runCatching { graph.accounts.state.value!!.api.ping() } }
        val shown = waitFor("core's no-newer words") { nexus.shown.value?.takeIf { it.music == NO_NEWER } }
        assertFalse("not before core's own check was refused (C80)", shown.musicNeedsAttention)
        return graph to nexus
    }

    @Test
    fun tryAgainChecksOnlyUnderCoresLimitAndTheNoticeIsToldOnceInFront() {
        val (graph, nexus) = refused()
        val said = CopyOnWriteArrayList<String>()
        listening.launch { graph.toasts.shown.collect { said += it } }
        Thread.sleep(200)

        // At once after the refusal: core sends nothing; the toast says it just checked.
        val before = pings()
        val failure = Nexus.lastFailure
        graph.checkMusicNow()
        waitFor("the just-checked toast") { said.takeIf { JUST_CHECKED in it } }
        assertFalse(press(nexus))
        Thread.sleep(500)
        assertEquals("nothing to the music server", before, pings())
        assertFalse(nexus.checkPressed.value)
        assertSame("core took the press", failure, Nexus.lastFailure)

        // 30 s on: one check, shown working until it is answered (refused).
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        assertTrue(press(nexus))
        waitFor("the check answered") { true.takeIf { !nexus.checkPressed.value } }
        assertEquals("one check", before + 1, pings())
        waitFor("core's notice on") { nexus.shown.value?.takeIf { it.musicNeedsAttention } }
        Thread.sleep(500)
        assertFalse("not from the background", NO_NEWER in said)

        // In front: once; behind and in front again: not again.
        graph.front.value = true
        waitFor("the notice as a toast") { said.takeIf { NO_NEWER in it } }
        graph.front.value = false
        Thread.sleep(200)
        graph.front.value = true
        Thread.sleep(500)
        assertEquals(1, said.count { it == NO_NEWER })

        // Within 30 s of that answer: nothing again.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        assertFalse(press(nexus))
        Thread.sleep(500)
        assertEquals(before + 1, pings())

        // The password put back; 30 s after the last answer, a press is accepted: the notice goes.
        standIn.refusesEveryLogin = false
        ShadowSystemClock.advanceBy(Duration.ofSeconds(21))
        assertTrue(press(nexus))
        waitFor("the login taken back") { true.takeIf { graph.accounts.state.value?.api?.login?.setAside?.value == false } }
        waitFor("the notice gone") { nexus.shown.value?.takeIf { !it.musicNeedsAttention && it.music != NO_NEWER } }
        assertFalse(nexus.checkPressed.value)
        assertEquals(1, said.count { it == NO_NEWER })
    }

    @Test
    fun tryAgainInOfflineModeSaysOfflineAndSendsNothing() {
        val (graph, nexus) = refused()
        val said = CopyOnWriteArrayList<String>()
        listening.launch { graph.toasts.shown.collect { said += it } }
        graph.switchOffline(true)
        waitFor("core told Offline") { true.takeIf { graph.offline.on } }
        Thread.sleep(200)
        // Past core's limit, so a press that reached core would be refused only for Offline.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        val before = pings()
        graph.checkMusicNow()
        waitFor("the Offline toast") { said.takeIf { OFFLINE in it } }
        Thread.sleep(500)
        assertFalse("never \"just checked\" in Offline", JUST_CHECKED in said)
        assertEquals("nothing to the music server", before, pings())
        assertFalse(nexus.checkPressed.value)
    }
}
