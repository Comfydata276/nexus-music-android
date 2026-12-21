package org.medianexus.music.nexus

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.DatabasesClosed
import org.medianexus.music.Graph
import org.medianexus.music.graph
import org.medianexus.music.store.SecretBox
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.settings.RecordingSetting
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Navigator
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * **A2: yearly recap recording on by default**, as the app's own driver of the shared core meets
 * it over HTTPS to the stand-in backend: what the journal records in (core's `recap_form`, in the
 * native writer: the off marker beside the switch file), when its routing changes, and which
 * presses reach the machine.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class RecapChoiceDriverTest {
    @get:Rule val databasesClosed = DatabasesClosed()
    @get:Rule val composeAwake = ComposeAwake()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()

        private const val CHOICE = "/nexus/api/events/recap/choice"
        private const val SEND = "/nexus/api/events/send"
        private val CHOSEN = Regex("\"choice\"\\s*:\\s*(null|\"([a-z_]+)\")")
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
        try {
            retire(app.graph)
        } finally {
            standIn.stop()
            File(app.noBackupFilesDir, "nexus-signin.sealed").delete()
        }
    }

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

    /** The app's objects made again (a new run), sealing with a box the test runner can open. */
    private fun plainGraph(): Graph {
        retire(app.graph)
        return Graph(app, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray): ByteArray? = sealed
        }).also { App::class.java.getDeclaredField("graph").apply { isAccessible = true }.set(app, it) }
    }

    /** Looks until it is so, the app's clock going on meanwhile. */
    private fun <T : Any> found(what: String, seconds: Long = 15, look: () -> T?): T = runBlocking {
        withTimeoutOrNull(seconds * 1_000) {
            var found = look()
            while (found == null) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(100))
                delay(20)
                found = look()
            }
            found
        } ?: throw AssertionError("not found: $what; asked ${standIn.asked.toList()}; chosen $chosen")
    }

    /** Every reply in flight has been taken by core, and the worker has run what it queued. */
    private fun settleWorker(nexus: Nexus) {
        val calls = Nexus::class.java.getDeclaredField("calls").apply { isAccessible = true }
            .get(nexus) as java.util.concurrent.ThreadPoolExecutor
        val worker = Nexus::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(nexus) as java.util.concurrent.ScheduledExecutorService
        runBlocking {
            withTimeout(15_000) {
                while (true) {
                    while (calls.activeCount > 0 || calls.queue.isNotEmpty()) delay(10)
                    worker.submit {}.get(10, TimeUnit.SECONDS)
                    if (calls.activeCount == 0 && calls.queue.isEmpty()) break
                }
            }
        }
    }

    // ---- the stand-in's recap recording -------------------------------------------------------

    /** The account's recording as the server keeps it, the life its answers are stamped with, and
     *  each choice sent to it in order ("read" for a read). */
    @Volatile private var recording = "not_told"
    @Volatile private var life = 1L
    private val chosen = CopyOnWriteArrayList<String>()
    @Volatile private var reachable = true

    /** When set, an upload of plays (either form) waits at the server until [sendRelease] (its
     *  arrival said by [sendArrived]), then every play of it is taken. */
    @Volatile private var holdSend = false
    private val sendArrived = CountDownLatch(1)
    private val sendRelease = CountDownLatch(1)

    /** When set, a read (a choice of null) waits at the server until [readRelease], its arrival
     *  said by [readArrived]; it is answered with the life as it is at the release. */
    @Volatile private var holdRead = false
    private val readArrived = CountDownLatch(1)
    private val readRelease = CountDownLatch(1)

    /** When set, a Switch on ("on") waits at the server until [onRelease], its arrival said by
     *  [onArrived]. */
    @Volatile private var holdOn = false
    private val onArrived = CountDownLatch(1)
    private val onRelease = CountDownLatch(1)

    private fun hello(): MockResponse {
        val plain = standIn.feature("hello_recap")
        val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
        val more = JsonObject(body + ("has" to JsonArray(body.getValue("has").jsonArray + JsonPrimitive("recap_choice_1"))))
        return MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(more.toString()).build()
    }

    private fun server() {
        standIn.answer = { request ->
            if (!reachable && request.url.encodedPath != "/nexus/api/signin") MockResponse.Builder().code(503).build()
            else when (request.url.encodedPath) {
                "/nexus/api/hello" -> hello()
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice", life)
                CHOICE -> {
                    val word = CHOSEN.find(request.body!!.utf8())?.groupValues?.get(2).orEmpty()
                    if (word.isEmpty() && holdRead) {
                        readArrived.countDown()
                        readRelease.await(30, TimeUnit.SECONDS)
                    }
                    if (word == "on" && holdOn) {
                        onArrived.countDown()
                        onRelease.await(30, TimeUnit.SECONDS)
                    }
                    chosen += word.ifEmpty { "read" }
                    when (word) {
                        "shown", "on" -> if (recording != "accepted") recording = "on"
                        "off" -> recording = "off"
                    }
                    standIn.recapState(recording, life)
                }
                SEND -> {
                    val events = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("events").jsonArray
                    if (holdSend) {
                        sendArrived.countDown()
                        sendRelease.await(30, TimeUnit.SECONDS)
                    }
                    standIn.feature("events_taken", ids = events.map { (it.jsonObject.getValue("id") as JsonPrimitive).content })
                }
                "$SEND/recap" -> {
                    val events = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("events").jsonArray
                    if (holdSend) {
                        sendArrived.countDown()
                        sendRelease.await(30, TimeUnit.SECONDS)
                    }
                    standIn.feature("recap_events_taken", ids = events.map { (it.jsonObject.getValue("id") as JsonPrimitive).content })
                }
                else -> standIn.there(request)
            }
        }
    }

    private fun signedIn(): Pair<Graph, Nexus> {
        val graph = plainGraph()
        graph.resumed.value = true
        server()
        standIn.signIn(app, advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
        val nexus = graph.nexus!!
        found("the recording notice") { nexus.shown.value?.notice }
        nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        found("signed in") { nexus.appSession.value?.takeIf { it.verified } }
        found("the journal's account") { graph.recording.scope() }
        return graph to nexus
    }

    private fun recapDirectory(life: Long) =
        File(app.noBackupFilesDir, "listening-recap/${BackendStandIn.BACKEND_ID}/7/$life")

    private fun segments(folder: File): Map<String, Long> =
        folder.listFiles().orEmpty().filter { it.extension == "events" }.associate { it.name to it.length() }

    private fun recapFiles(life: Long) = recapDirectory(life).listFiles { file -> file.extension == "events" }.orEmpty().size

    private fun play(id: String) = Listening.Start(
        org.medianexus.music.net.Song(id = id, title = "Fixture song", genre = "Rock"),
        PlayOrigin.from("queue"), PlayBegan.HERE, PlaySound.STREAM, 0,
    )

    /** A play captured now, and the journal's writer past it. */
    private fun played(graph: Graph, scope: JournalScope, id: String) {
        graph.recording.capture(play(id))
        runBlocking { withTimeout(15_000) { graph.recording.continuation(scope, id) } }
    }

    @Test
    fun aFirstRunRecordsNothingInTheRecapFormBeforeOkAndSwitchesAtOnceAfterIt() {
        val (graph, nexus) = signedIn()
        val view = found("the notice, wanted") { nexus.recapChoice.value?.takeIf { it.noticeWanted && it.recording == "not_told" } }
        val folder = recapDirectory(1)
        // Core's Switch off at the server's not_told: the off marker is on disk, and no switch.
        found("the off marker") { File(folder, "off.json").takeIf(File::isFile) }
        assertFalse(File(folder, "switch.json").exists())
        assertFalse(graph.recording.recaps(view.scope))
        played(graph, view.scope, "before-ok")
        assertEquals("nothing in the recap form before OK", 0, recapFiles(1))

        nexus.recapChoose(view.scope, RecapPress.OK)
        found("OK told to the server") { chosen.takeIf { "shown" in it } }
        // Core's Switch on at the server's yes: the journal's routing changes in this run.
        found("the journal in the recap form") { true.takeIf { graph.recording.recaps(view.scope) } }
        assertTrue(File(folder, "switch.json").isFile)
        assertFalse(File(folder, "off.json").exists())
        assertEquals(1, nexus.recapChoicesTold.get())
        assertEquals(1, chosen.count { it == "shown" })
        played(graph, view.scope, "after-ok")
        assertEquals("a play after OK is in the recap form", 1, recapFiles(1))
    }

    @Test
    fun aSwitchOffRoutesTheJournalAtOnceAndHoldsAcrossARestartWithoutTheServer() {
        recording = "on"
        val (graph, nexus) = signedIn()
        val view = found("the switch on") { nexus.recapChoice.value?.takeIf { it.switchOn == true && !it.working } }
        found("the journal in the recap form") { true.takeIf { graph.recording.recaps(view.scope) } }
        val folder = recapDirectory(1)
        played(graph, view.scope, "while-on")
        assertEquals(1, recapFiles(1))

        nexus.recapChoose(view.scope, RecapPress.SWITCH_OFF)
        found("Switch off told to the server") { chosen.takeIf { "off" in it } }
        found("the journal in the old form") { true.takeIf { !graph.recording.recaps(view.scope) } }
        // The Off holds in memory at once (R-A2P round 2, item 1); its marker lands on the writer.
        found("the off marker on disk") { true.takeIf { File(folder, "off.json").isFile && !File(folder, "switch.json").exists() } }
        assertTrue(File(folder, "off.json").isFile)
        assertFalse(File(folder, "switch.json").exists())
        val kept = segments(folder)
        played(graph, view.scope, "after-off")
        assertEquals("nothing more in the recap form after Switch off",
            kept, segments(folder))

        // A new run with no server: what is on disk decides, and it is off.
        reachable = false
        val again = plainGraph()
        again.resumed.value = true
        again.started()
        val scope = found("the journal's account again") { again.recording.scope() }
        played(again, scope, "offline-restart")
        assertFalse(again.recording.recaps(scope))
        assertEquals(kept, segments(folder))
    }

    /**
     * R-A2P must fix 3: while an earlier turn's effects wait on the journal writer (an upload's
     * Taken, the writer held as by a slow disk), a reply moves the account to a new life. The
     * machine has moved on; what is published (the view and the kept sign-in) has not. A press on
     * the still-visible notice is not told to the machine.
     */
    @Test
    fun aPressIsNotToldAcrossALifeTheMachineHasMovedTo() {
        val (graph, nexus) = signedIn()
        val view = found("the notice, wanted") { nexus.recapChoice.value?.takeIf { it.noticeWanted && it.scope.life.content == "1" } }
        settleWorker(nexus)
        // An upload of a play, held at the server.
        holdSend = true
        graph.recording.capture(play("held-upload"))
        found("the play's upload at the server") { true.takeIf { sendArrived.count == 0L } }
        // A read, held at the server too: it is answered later, at the next life.
        holdRead = true
        ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
        nexus.recapWanted()
        found("a read at the server") { true.takeIf { readArrived.count == 0L } }
        val release = CountDownLatch(1)
        val holding = CountDownLatch(1)
        graph.recording.recapEffect(buildJsonObject { put("hold", buildJsonObject {}) }, {}) {
            holding.countDown()
            release.await(30, TimeUnit.SECONDS)
        }
        val calls = Nexus::class.java.getDeclaredField("calls").apply { isAccessible = true }
            .get(nexus) as java.util.concurrent.ThreadPoolExecutor
        val worker = Nexus::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(nexus) as java.util.concurrent.ScheduledExecutorService
        val awaiting = Nexus::class.java.getDeclaredField("awaiting").apply { isAccessible = true }
        fun waiting() = worker.submit<Boolean> { awaiting.get(nexus) != null }.get(10, TimeUnit.SECONDS)
        try {
            assertTrue(holding.await(10, TimeUnit.SECONDS))
            assertFalse("nothing waits on the writer yet", waiting())
            sendRelease.countDown()
            // The upload's answer: its Taken waits on the held writer, and every later batch behind it.
            found("the upload's Taken waiting on the writer") { true.takeIf { waiting() } }
            val published = nexus.recapChoice.value?.scope
            // The read answered at the next life: the machine moves on, what is published does not.
            life = 2
            val reads = chosen.count { it == "read" }
            readRelease.countDown()
            found("the read answered") { chosen.takeIf { list -> list.count { it == "read" } > reads } }
            found("the read's answer taken by core") { true.takeIf { calls.activeCount == 0 && calls.queue.isEmpty() } }
            worker.submit {}.get(10, TimeUnit.SECONDS)
            assertTrue("still waiting on the writer", waiting())
            assertEquals("published: still the old life", view.scope, published)
            assertEquals(view.scope, nexus.recapChoice.value?.scope)
            val told = nexus.recapChoicesTold.get()
            nexus.recapChoose(view.scope, RecapPress.OK)
            worker.submit {}.get(10, TimeUnit.SECONDS)
            assertEquals("no press told across the life", told, nexus.recapChoicesTold.get())
            assertEquals(0, chosen.count { it == "shown" })
        } finally {
            sendRelease.countDown()
            readRelease.countDown()
            release.countDown()
        }
        found("the old life's view gone") { true.takeIf { nexus.recapChoice.value?.scope != view.scope } }
        settleWorker(nexus)
        assertEquals(0, chosen.count { it == "shown" })
    }

    // ---- R-A2P round 2, item 1: nothing more in the recap form once core has said Off ------------

    /** The writer held as by a slow disk: [release] lets it go; returns once it is held. */
    private fun holdWriter(graph: Graph, release: CountDownLatch) {
        val holding = CountDownLatch(1)
        graph.recording.recapEffect(buildJsonObject { put("hold", buildJsonObject {}) }, {}) {
            holding.countDown()
            release.await(30, TimeUnit.SECONDS)
        }
        assertTrue("the writer held", holding.await(10, TimeUnit.SECONDS))
    }

    private fun waitingOnTheWriter(nexus: Nexus): Boolean {
        val worker = Nexus::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(nexus) as java.util.concurrent.ScheduledExecutorService
        val awaiting = Nexus::class.java.getDeclaredField("awaiting").apply { isAccessible = true }
        return worker.submit<Boolean> { awaiting.get(nexus) != null }.get(10, TimeUnit.SECONDS)
    }

    private fun callsIdle(nexus: Nexus): Boolean {
        val calls = Nexus::class.java.getDeclaredField("calls").apply { isAccessible = true }
            .get(nexus) as java.util.concurrent.ThreadPoolExecutor
        return calls.activeCount == 0 && calls.queue.isEmpty()
    }

    private fun workerPast(nexus: Nexus) {
        val worker = Nexus::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(nexus) as java.util.concurrent.ScheduledExecutorService
        worker.submit {}.get(10, TimeUnit.SECONDS)
    }

    /** On, a play written in the recap form, and its upload's Taken waiting on a held writer. */
    private fun onWithTakenWaiting(release: CountDownLatch): Triple<Graph, Nexus, JournalScope> {
        recording = "on"
        val (graph, nexus) = signedIn()
        val view = found("the switch on") { nexus.recapChoice.value?.takeIf { it.switchOn == true && !it.working } }
        found("the journal in the recap form") { true.takeIf { graph.recording.recaps(view.scope) } }
        settleWorker(nexus)
        holdSend = true
        graph.recording.capture(play("while-on"))
        found("the play's upload at the server") { true.takeIf { sendArrived.count == 0L } }
        assertEquals("the play while On is in the recap form", 1, recapFiles(1))
        return Triple(graph, nexus, view.scope)
    }

    /** Captured while core's Off waits behind the writer: a play and an action. After the writer
     *  goes on: no recap segment grew, and the play is in the ordinary journal. */
    private fun capturedUnderTheOff(graph: Graph, nexus: Nexus, scope: JournalScope, release: CountDownLatch) {
        val folder = recapDirectory(1)
        val kept = segments(folder)
        graph.recording.capture(play("under-the-off"))
        graph.recording.record(graph.recording.press(scope.person), listOf(RecapAction.Download(true, "s1")))
        release.countDown()
        found("the off marker") { File(folder, "off.json").takeIf(File::isFile) }
        settleWorker(nexus)
        assertEquals("no recap segment grew after core said Off (no play, no action)", kept, segments(folder))
        val ordinary = runBlocking { withTimeout(15_000) { graph.recording.continuation(scope, "under-the-off") } }
        assertTrue("the play under the Off is in the ordinary journal", ordinary != null)
    }

    /** Off from another device: a read already out comes back Off while an upload's Taken waits
     *  on the writer; a play and an action are captured before the writer goes on. */
    @Test
    fun anOffReadWhileTheWriterIsHeldKeepsTheNextPlayAndActionOutOfTheRecapForm() {
        val release = CountDownLatch(1)
        val (graph, nexus, scope) = onWithTakenWaiting(release)
        holdRead = true
        ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
        nexus.recapWanted()
        found("a read at the server") { true.takeIf { readArrived.count == 0L } }
        try {
            holdWriter(graph, release)
            sendRelease.countDown()
            found("the upload's Taken waiting on the writer") { true.takeIf { waitingOnTheWriter(nexus) } }
            recording = "off"
            val reads = chosen.count { it == "read" }
            readRelease.countDown()
            found("the read answered Off") { chosen.takeIf { list -> list.count { it == "read" } > reads } }
            found("the read's answer taken by core") { true.takeIf { callsIdle(nexus) } }
            workerPast(nexus)
            assertTrue("core's Off still waits behind the writer", waitingOnTheWriter(nexus))
            capturedUnderTheOff(graph, nexus, scope, release)
        } finally {
            sendRelease.countDown()
            readRelease.countDown()
            release.countDown()
        }
    }

    /** The same with Switch off pressed here, while an earlier batch waits on the writer. */
    @Test
    fun aSwitchOffPressedWhileTheWriterIsHeldKeepsTheNextPlayAndActionOutOfTheRecapForm() {
        val release = CountDownLatch(1)
        val (graph, nexus, scope) = onWithTakenWaiting(release)
        try {
            holdWriter(graph, release)
            sendRelease.countDown()
            found("the upload's Taken waiting on the writer") { true.takeIf { waitingOnTheWriter(nexus) } }
            val told = nexus.recapChoicesTold.get()
            nexus.recapChoose(scope, RecapPress.SWITCH_OFF)
            workerPast(nexus)
            assertEquals("Switch off told to core", told + 1, nexus.recapChoicesTold.get())
            assertTrue("core's Off still waits behind the writer", waitingOnTheWriter(nexus))
            capturedUnderTheOff(graph, nexus, scope, release)
        } finally {
            sendRelease.countDown()
            release.countDown()
        }
        found("Switch off told to the server") { chosen.takeIf { "off" in it } }
    }

    // ---- R-A2P round 2, item 2 (the lead's ruling: an authorised path, pinned) ---------------------

    /** Closed with Back, then Settings On before any OK: nothing is recorded in the recap form
     *  until the server has confirmed the On; then the journal switches. */
    @Test
    fun closedThenSettingsOnRecordsInTheRecapFormOnlyAfterTheServerConfirmsIt() {
        val (graph, nexus) = signedIn()
        val view = found("the notice, wanted") { nexus.recapChoice.value?.takeIf { it.noticeWanted && it.recording == "not_told" } }
        val folder = recapDirectory(1)
        found("the off marker") { File(folder, "off.json").takeIf(File::isFile) }
        nexus.recapChoose(view.scope, RecapPress.CLOSED)
        settleWorker(nexus)
        holdOn = true
        try {
            found("Settings shows the switch, off") { nexus.recapChoice.value?.takeIf { it.switchOn == false && !it.working } }
            nexus.recapChoose(view.scope, RecapPress.SWITCH_ON)
            found("the On at the server, not answered yet") { true.takeIf { onArrived.count == 0L } }
            played(graph, view.scope, "while-on-is-out")
            assertEquals("nothing in the recap form before the server confirms On", 0, recapFiles(1))
            assertFalse("no switch before the server confirms On", File(folder, "switch.json").exists())
            assertFalse(graph.recording.recaps(view.scope))
        } finally {
            onRelease.countDown()
        }
        found("the journal in the recap form") { true.takeIf { graph.recording.recaps(view.scope) } }
        assertTrue(File(folder, "switch.json").isFile)
        assertFalse(File(folder, "off.json").exists())
        assertEquals("no OK was sent", 0, chosen.count { it == "shown" })
        played(graph, view.scope, "after-on")
        assertEquals("a play after the confirmed On is in the recap form", 1, recapFiles(1))
    }

    @Test
    fun aboutStopsPollingRecapChoiceWhileNowPlayingCoversIt() {
        val (graph, nexus) = signedIn()
        found("recap choice ready") { nexus.recapChoice.value }
        settleWorker(nexus)
        val worker = Nexus::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(nexus) as java.util.concurrent.ScheduledExecutorService
        val wakeAccount = Nexus::class.java.getDeclaredMethod("wakeAccount").apply { isAccessible = true }
        fun advanceAndWake() {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
            worker.submit { wakeAccount.invoke(nexus) }.get(10, TimeUnit.SECONDS)
            settleWorker(nexus)
        }

        val ui = Ui(graph, Navigator.fresh())
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                NexusTheme(THEMES[0]) {
                    CompositionLocalProvider(LocalUi provides ui) {
                        RecordingSetting(graph)
                    }
                }
            }
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            settleWorker(nexus)

            // About is in front (Now Playing closed): the 15 s poll fires.
            val readsBefore = chosen.count { it == "read" }
            advanceAndWake()
            val readsWhileOpen = chosen.count { it == "read" }
            assertTrue("About in front must re-read recap choice after 15 s", readsWhileOpen > readsBefore)

            // Full-screen Now Playing covers Settings -> About: polling must stop.
            ui.nowPlaying = true
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            settleWorker(nexus)
            advanceAndWake()
            val readsWhileCovered = chosen.count { it == "read" }
            assertEquals(
                "About covered by full-screen Now Playing must not poll recap choice after 15 s",
                readsWhileOpen,
                readsWhileCovered,
            )

            // Closing Now Playing brings About back to the front: polling resumes.
            ui.nowPlaying = false
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            settleWorker(nexus)
            advanceAndWake()
            assertTrue(
                "closing Now Playing over About must resume recap choice refresh",
                chosen.count { it == "read" } > readsWhileCovered,
            )
        } finally {
            runCatching { if (!controller.get().isDestroyed) controller.pause().stop().destroy() }
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }
    }
}
