package org.medianexus.music

import java.io.File
import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.medianexus.music.net.Found
import org.medianexus.music.net.OfflineSwitch
import org.medianexus.music.net.Song
import org.medianexus.music.net.Subsonic
import org.medianexus.music.nexus.RecapAction
import org.medianexus.music.nexus.RecordedActions
import org.medianexus.music.store.Account
import org.medianexus.music.store.AccountDirs
import org.medianexus.music.store.Settings

/**
 * P69 Part 2, rule 1 for likes, on the account as the app builds it: a like is recorded when
 * it takes effect (the server has it, or it is held on the phone for sending), under the press
 * of the tap, never when the server refuses it; a held like keeps its press, so its replay, even
 * after a restart, offers the same press again (the journal writes it once: the bridge's
 * `a_like_offered_again_by_its_replay_is_recorded_once_across_restarts`).
 */
class RecapLikesTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val notForEver: Timeout = Timeout.seconds(120)

    private inner class Server : Dispatcher() {
        val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val changes = Channel<String>(Channel.UNLIMITED)
        @Volatile var refuse = false

        /** What the server has liked, as its Liked songs answers it: the account reads it
         *  again after a change is taken or refused. */
        val starred: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

        override fun dispatch(request: RecordedRequest): MockResponse {
            val endpoint = request.url.encodedPath.substringAfterLast('/').removeSuffix(".view")
            val id = request.url.queryParameter("id").orEmpty()
            if (endpoint == "star" || endpoint == "unstar") {
                asked += "$endpoint $id"
                changes.trySend("$endpoint $id")
                if (refuse) return json(""""status":"failed","version":"1.16.1","error":{"code":50,"message":"Not allowed"}""")
                if (endpoint == "star") starred += id else starred -= id
            }
            if (endpoint == "getStarred2") {
                val songs = synchronized(starred) { starred.joinToString(",") { """{"id":"$it","title":"One"}""" } }
                return json(""""status":"ok","version":"1.16.1","starred2":{"song":[$songs]}""")
            }
            return json(""""status":"ok","version":"1.16.1","type":"navidrome","serverVersion":"0.58.0"""")
        }

        private fun json(body: String) = MockResponse.Builder().code(200).setHeader("Content-Type", "application/json")
            .body("""{"subsonic-response":{$body}}""").build()
    }

    private val web = MockWebServer()
    private val server = Server()
    private val song = Song(id = "s1", title = "One")
    private val switch = OfflineSwitch(initially = true)
    private val watching = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val checks = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)
    private val watch = ServerWatch(watching, ping = {
        val answer = CompletableDeferred<Unit>()
        checks.send(answer)
        answer.await()
    }, cameOnline = {}, signInGone = {})

    private var recap = RecordedActions()
    private lateinit var account: AccountGraph

    @Before
    fun start() {
        web.dispatcher = server
        web.start()
        watch.manual(true)
        account = build(AccountDirs(folder.newFolder("data"), folder.newFolder("cache")))
    }

    private fun build(dirs: AccountDirs): AccountGraph {
        val api = Subsonic(web.url("/").toString(), "tester", "pass", OkHttpClient(), switch)
        return AccountGraph(
            Account(api.server, api.username, "key", dirs), api, Dispatchers.IO,
            AccountWiring(kotlinx.coroutines.flow.MutableStateFlow(Settings()), watch.state, suspect = { watch.check() },
                pause = { kotlinx.coroutines.delay(it.coerceAtMost(20)) }, recap = recap),
        )
    }

    @After
    fun stop() {
        runBlocking { account.closeAndJoin() }
        watching.cancel()
        web.close()
    }

    private val heldFile get() = File(account.account.dirs.data, "held.json")

    /** Offline mode off, and every check of the server answered from now on (a refusal makes
     *  the account look again). */
    private suspend fun online() {
        switch.on = false
        watching.launch { for (check in checks) check.complete(Unit) }
        watch.manual(false)
        watch.state.first { !it.offline }
    }

    /** Likes or unlikes, and returns once the phone's copy of Liked songs shows it. */
    private suspend fun setAndBeAcknowledged(liked: Boolean) = coroutineScope {
        val acknowledged = async(start = CoroutineStart.UNDISPATCHED) {
            account.pages.changes.first { (key, value) -> key == "liked" && (value as Found).songs.any { it.id == song.id } == liked }
        }
        account.likes.set(song, liked)
        acknowledged.await()
    }

    @Test
    fun aLikeTheServerTookIsRecordedUnderTheTapsPress() = runBlocking<Unit> {
        account.pages.put(account.library.liked(), Found())
        online()
        setAndBeAcknowledged(true)
        assertEquals("star s1", server.changes.receive())
        val recorded = recap.arrived.receive()
        assertEquals(recap.presses.single(), recorded.press)
        assertEquals(listOf(RecapAction.Like("id", "s1", true)), recorded.actions)
        assertTrue("a replay may offer it again: claimed", recorded.claim)
        account.flush()
        assertEquals(1, recap.records.size)
    }

    /** Each step's wait, with what stood when it was given up (K4: this test once hung for its
     *  whole 120 s without saying where; it has not been seen again in hundreds of runs). Returns
     *  as soon as the step is done. */
    private suspend fun <T : Any> step(what: String, wait: suspend () -> T): T = withTimeoutOrNull(20_000) { wait() }
        ?: throw AssertionError("$what: not done in 20 s; liked=${account.likes.liked.value} held=${account.held.queued.value} reach=${watch.state.value} asked=${server.asked.toList()}")

    @Test
    fun aLikeTheServerRefusedRecordsNothing() = runBlocking<Unit> {
        account.pages.put(account.library.liked(), Found(songs = listOf(song)))
        server.starred += song.id
        step("online") { online() }
        // Shown as liked first: an unlike of a song not shown as liked is no change at all. Read
        // from the server's Liked songs, which has it (K4): the page put above is seen only if it
        // lands before the account's first reading of it at start, and otherwise the like came
        // from whichever read of Liked songs going online happened to make.
        account.likes.refresh()
        step("shown as liked") { account.likes.liked.first { song.id in it } }
        server.refuse = true
        account.likes.set(song, false)
        assertEquals("unstar s1", step("the unlike sent") { server.changes.receive() })
        step("shown as liked again after the refusal") { account.likes.liked.first { song.id in it } }
        step("flushed") { account.flush() }
        assertEquals(emptyList<RecordedActions.Recorded>(), recap.records.toList())
    }

    @Test
    fun aLikeHeldOfflineIsRecordedThenAndItsReplayAfterARestartOffersTheSamePress() = runBlocking<Unit> {
        account.pages.put(account.library.liked(), Found())
        setAndBeAcknowledged(true)
        val held = recap.arrived.receive()
        val press = recap.presses.single()
        assertEquals(press, held.press)
        assertEquals(listOf(RecapAction.Like("id", "s1", true)), held.actions)
        assertTrue(held.claim)
        assertTrue("the press is kept with the held like", press.id in heldFile.readText())
        assertEquals(0, server.asked.size)
        // The app is started again before the like is delivered.
        val dirs = account.account.dirs
        account.closeAndJoin()
        org.medianexus.music.store.HeldChanges.restarted(heldFile)
        recap = RecordedActions()
        account = build(dirs)
        online()
        assertEquals("star s1", server.changes.receive())
        val replayed = recap.arrived.receive()
        assertEquals("the replay is the original press, not a new one", press, replayed.press)
        assertEquals(listOf(RecapAction.Like("id", "s1", true)), replayed.actions)
        assertTrue(replayed.claim)
        assertEquals(emptyList<Any>(), recap.presses.toList())
    }
}
