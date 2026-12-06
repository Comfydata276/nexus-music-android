package org.medianexus.music.playback

import android.app.Notification
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.media3.session.MediaController
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.core.Core
import org.medianexus.music.graph
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.PhoneLink
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * P34 round 3, MUST 1: a start asked for here and looked up first is timed from the tap that
 * asked for it, through the service's own entrances (a menu's Play, the car's request, a page's
 * PLAY), the app reporting what happened and the real bridge deciding which press the start
 * belongs to. Each is read from the bridge's own view of its activation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, shadows = [LegacyMediaCallerShadow::class])
class StartCreditTest {
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    private val app = RuntimeEnvironment.getApplication()
    private val server = StandInServer()
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** What the bridge said after each turn: its view holds core's activation and its start. */
    private val views = mutableListOf<JsonObject>()
    /** What the app told the bridge, turn by turn (round 4: the port's events). */
    private val inputs = mutableListOf<JsonObject>()
    private val link = PhoneLink(
        app.graph.scope, { true }, {}, { emptyMap() },
        clock = SystemClock::elapsedRealtime, dispatcher = StandardTestDispatcher(scheduler),
        nativeTurn = { input, port ->
            synchronized(views) { inputs += input }
            Core.nexusLink(input, port).also { synchronized(views) { views += it } }
        },
        oneHost = true,
    )
    private var originalLink: PhoneLink? = null
    private lateinit var service: PlaybackService
    private lateinit var inside: PlaybackService.Inside
    private lateinit var controller: MediaController

    private fun songs(prefix: String) = (0 until 4).joinToString(",") { """{"id":"$prefix$it","title":"Song $prefix$it","duration":180}""" }

    @Before
    fun start() {
        kotlinx.coroutines.runBlocking { app.graph.session.restored() }
        server.holdStreams = true
        server.answersById["getPlaylist p1"] = """"playlist":{"id":"p1","name":"First","songCount":4,"entry":[${songs("a")}]}"""
        server.start()
        server.signIn(app)
        // (The car plays a list in the order chosen for it on the phone, since P37: never
        // chosen, newest first, which with no dates here is a3 first. These tests are about
        // a start's timing and tickets, so p1 is in its own order, a0 first, as they expect.)
        val order = org.medianexus.music.library.ListView.OWN
        val graph = app.graph
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(30_000) {
                graph.chooseAndWait(org.medianexus.music.sync.Chosen.Did.Sort("playlist:p1", order, false),
                    checkNotNull(graph.accounts.state.value))
            }
        }
        val saved = checkNotNull(graph.settings.value.lists["playlist:p1"])
        assertEquals(order to true, saved.sort to saved.sortChosen)
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = "com.example.car"
            applicationInfo = ApplicationInfo().apply { packageName = "com.example.car"; uid = 10123 }
        })
        shadowOf(app.packageManager).setPackagesForUid(10123, "com.example.car")
        android.provider.Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", "com.example.car/.Listener")
        Core.warm()
        originalLink = app.graph.phoneLink
        ReflectionHelpers.setField(app.graph, "phoneLink", link)
        link.open(Core.nexusMachine(link = true, oneHost = true), {}, {})
        service = Robolectric.buildService(PlaybackService::class.java).create().get()
        service.foreground = object : PlaybackService.Foreground {
            var inIt = false
            override fun isIn() = inIt
            override fun enter(notification: Notification) { inIt = true }
            override fun leave() { inIt = false }
        }
        inside = service.inside()
        service.addSession(inside.session)
        shadowOf(app).setComponentNameAndServiceForBindService(
            android.content.ComponentName(app, PlaybackService::class.java),
            service.onBind(android.content.Intent(androidx.media3.session.MediaLibraryService.SERVICE_INTERFACE)),
        )
        val connecting = MediaController.Builder(app, inside.session.token).buildAsync()
        settle()
        controller = connecting.get()
        app.graph.player.connect()
        settle()
    }

    @After
    fun stop() {
        scope.cancel()
        controller.release()
        app.graph.player.release()
        service.onDestroy()
        ReflectionHelpers.setField(app.graph, "phoneLink", originalLink)
        android.provider.Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", "")
        settle()
        server.stop()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(what: String, done: () -> Boolean) {
        val limit = System.nanoTime() + 30_000_000_000L
        while (!done()) {
            settle()
            check(System.nanoTime() < limit) { "$what: not within thirty seconds" }
            Thread.sleep(5)
        }
    }

    /** The link's turns, run now. */
    private fun turns() {
        repeat(3) {
            link.wake()
            settle()
            scheduler.runCurrent()
            settle()
        }
    }

    private fun host() = synchronized(views) { (views.last()["snapshot"] as JsonObject)["host"] as JsonObject }
    private fun started() = (host()["started_at_ms"] as? JsonPrimitive)?.longOrNull

    /** The car chooses an id, as Android Auto does (the platform session's playFromMediaId). */
    private fun car(id: String) {
        val implementation = ReflectionHelpers.getField<Any>(inside.session, "impl")
        val stub = ReflectionHelpers.getField<Any>(implementation, "sessionLegacyStub")
        ReflectionHelpers.callInstanceMethod<Any?>(stub, "onPlayFromMediaId", ClassParameter.from(String::class.java, id), ClassParameter.from(Bundle::class.java, Bundle.EMPTY))
        settle()
    }

    /** The port's events the app sent, in order, by kind ("asked", "loaded", "dropped", ...). */
    private fun sent(): List<Pair<String, JsonObject>> = synchronized(views) {
        inputs.flatMap { (it["events"] as? kotlinx.serialization.json.JsonArray).orEmpty() }
            .map { event -> (event as JsonObject).entries.single().let { (kind, body) -> kind to (body as JsonObject) } }
    }

    private fun ticketOf(body: JsonObject) = (body["ticket"] as? JsonPrimitive)?.longOrNull

    private val side get() = ReflectionHelpers.getField<LinkSide>(service, "linkSide")

    @Test
    fun aPausedPeerAdoptionCannotClaimThePhonesLaterPlay() {
        // What the service records, read where it hands the Start over: this account records
        // under a journal scope of its own, and the Starts are kept here instead of written.
        val recorded = mutableListOf<org.medianexus.music.nexus.Listening>()
        val journal = ReflectionHelpers.getField<Any>(app.graph.recording, "journal")
        val journalScope = org.medianexus.music.nexus.JournalScope(
            JsonPrimitive("02020202020202020202020202020202"), JsonPrimitive(1), JsonPrimitive(1))
        val accountGraph = checkNotNull(app.graph.accounts.state.value)
        ReflectionHelpers.setField(accountGraph, "account", accountGraph.account.copy(nexusPerson = journalScope.person))
        ReflectionHelpers.setField(journal, "current", journalScope)
        ReflectionHelpers.setField(service, "listening", ListeningPlayback(SystemClock::elapsedRealtime) { event, _ ->
            synchronized(recorded) { recorded += event }
            org.medianexus.music.nexus.EventId(1, recorded.size.toLong())
        })
        try {
            playHereAfterAPausedAdoption()
            // Media3's word that the sound advanced, as the sink gives it (streams are held here).
            val entry = checkNotNull(ReflectionHelpers.callInstanceMethod<Long?>(service, "entryOf",
                ClassParameter.from(androidx.media3.common.MediaItem::class.java, inside.exo.currentMediaItem)))
            ReflectionHelpers.callInstanceMethod<Any?>(service, "observeSounding", ClassParameter.from(java.lang.Long.TYPE, entry))
            settle()
            val starts = synchronized(recorded) { recorded.filterIsInstance<org.medianexus.music.nexus.Listening.Start>() }
            assertEquals(listOf("a0"), starts.map { it.songId })
            assertEquals(org.medianexus.music.nexus.PlayBegan.HERE, starts.single().began)
            assertEquals(org.medianexus.music.nexus.PlayBegan.HERE, starts.single().facts?.began)
        } finally {
            ReflectionHelpers.setField(journal, "current", null)
        }
    }

    private fun playHereAfterAPausedAdoption() {
        val song = Song(id = "a0", title = "First")
        val before = side.capture()
        val command = LinkSide.PlayerCommand(
            kotlinx.serialization.json.Json.parseToJsonElement(
                """{"do":"adopt","with":{"position":0,"paused":true,"context":"First"}}""",
            ) as JsonObject,
            kotlinx.serialization.json.Json.parseToJsonElement("""{"queue":[[["a0",false]],0]}"""),
            "elsewhere", before.revision, claim = false,
        )
        assertEquals(LinkSide.CHANGED, side.apply(command, before.revision, mapOf(song.id to song), before))
        assertEquals("a0", inside.player.queue.current()?.id)
        assertEquals(false, inside.exo.playWhenReady)
        settle()
        app.graph.player.playPause(PlayerAim.Here(app.graph.player.queue.value), wasPlaying = false)
        until("the phone's Play started the adopted song") { inside.exo.playWhenReady }
    }

    @Test
    fun aCarListHeldThreeSecondsIsTimedFromTheCarsTapAndEndsLoadedNotDropped() {
        // Round 4, MUST 1: the car chooses a list whose songs take three seconds; nothing
        // overtakes it. Its request ends `loaded` when Media3 hands its queue over, never
        // `dropped` first, and the music is the car's tap.
        val carGate = CountDownLatch(1)
        server.holdOnce["getPlaylist p1"] = carGate
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        val tapped = SystemClock.elapsedRealtime()
        car("play/playlist/p1")
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        carGate.countDown()
        until("the car's list played") { inside.player.queue.current()?.id == "a0" && inside.exo.playWhenReady }
        turns()
        assertEquals(tapped, started())
        val asked = sent().filter { it.first == "asked" }.map { ticketOf(it.second) }
        assertEquals(1, asked.size)
        assertEquals(listOf("loaded"), sent().filter { ticketOf(it.second) == asked.single() && it.first != "asked" }.map { it.first })
    }

    /** The car's voice, as Android Auto sends "play music" (the platform session's
     *  playFromSearch with no words). */
    private fun carVoice(words: String) {
        val implementation = ReflectionHelpers.getField<Any>(inside.session, "impl")
        val stub = ReflectionHelpers.getField<Any>(implementation, "sessionLegacyStub")
        ReflectionHelpers.callInstanceMethod<Any?>(stub, "onPlayFromSearch", ClassParameter.from(String::class.java, words), ClassParameter.from(Bundle::class.java, Bundle.EMPTY))
        settle()
    }

    @Test
    fun playMusicCarryingOnIsTimedFromItsRequestAndEndsLoaded() {
        // Round 5 (the fourth look's LATER 2): "play music" in the car, the queue paused; it is
        // carried on with. Its ticket ends `loaded` when the queue comes back from the session,
        // and the music is timed from the request, not from the turn that sees it (here 3 s on).
        org.junit.Assume.assumeTrue(org.medianexus.music.BuildConfig.NEXUS_ONE_HOST)
        val list = List(3) { Song(id = "v$it", title = "V $it") }
        app.graph.player.play(list, 0, "A list")
        until("the list played") { inside.player.queue.current()?.id == "v0" && inside.exo.playWhenReady }
        controller.pause()
        settle()
        turns()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        val asked = SystemClock.elapsedRealtime()
        carVoice("")
        until("it plays again") { inside.exo.playWhenReady }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        turns()
        assertEquals(asked, started())
        val ticket = sent().last { it.first == "asked" }.second.let(::ticketOf)
        assertEquals(listOf("loaded"), sent().filter { ticketOf(it.second) == ticket && it.first != "asked" }.map { it.first })
    }

    @Test
    fun anInAppPlaySetsNoChoosingAndOneThatPlaysNothingEndsItsTicket() {
        // Round 4, MUST 2: a page's PLAY being read does not make other devices hear "Busy"
        // (no `choosing`, with the switch on or off), and a PLAY that plays nothing (the
        // phone keeps no copy of the list) ends its ticket.
        val pageGate = CompletableDeferred<Unit>()
        service.beforeNamedStart = { pageGate.await() }
        app.graph.player.play(PlayerConnection.pageArgs("playlist:nothing-kept", 0, null, "Nothing kept"))
        settle()
        assertEquals(null, ReflectionHelpers.getField<Long?>(side, "choosing"))
        pageGate.complete(Unit)
        until("the PLAY came to nothing") { ReflectionHelpers.getField<Map<Long, Any>>(side, "open").isEmpty() }
        turns()
        assertEquals(null, ReflectionHelpers.getField<Long?>(side, "choosing"))
        val asked = sent().filter { it.first == "asked" }.map { ticketOf(it.second) }
        val ended = sent().filter { it.first == "loaded" || it.first == "dropped" }
        if (org.medianexus.music.BuildConfig.NEXUS_ONE_HOST) {
            assertEquals(1, asked.size)
            assertEquals(listOf("dropped" to asked.single()), ended.map { it.first to ticketOf(it.second) })
        } else {
            // (Switch off: an in-app PLAY opens no ticket at all, C6.)
            assertEquals(emptyList<Long?>(), asked)
        }
    }

    @Test
    fun aMenusPlayIsTimedFromItsTapNotFromWhenItsSongsCameBack() {
        // (An in-app PLAY carries a ticket in one-host mode only.)
        org.junit.Assume.assumeTrue(org.medianexus.music.BuildConfig.NEXUS_ONE_HOST)
        // A menu's Play on an album: its songs take three seconds to come. The music is the tap's.
        val gate = CompletableDeferred<Unit>()
        val album = List(3) { Song(id = "m$it", title = "M $it") }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        val tapped = SystemClock.elapsedRealtime()
        app.graph.player.afterLookup(scope, {
            gate.await()
            album
        }) { app.graph.player.play(it, 0, "An album") }
        settle()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        gate.complete(Unit)
        until("the album played") { inside.player.queue.current()?.id == "m0" && inside.exo.playWhenReady }
        turns()
        assertEquals(tapped, started())
    }

    @Test
    fun aCarListOvertakenByAPageTappedOnThePhoneLeavesNothingForThePage() {
        // In the car, list A is chosen and is slow; a long list B is tapped on the phone, read
        // off the main thread; A's request ends, dropped; B plays: B is B's tap, not A's.
        val carGate = CountDownLatch(1)
        server.holdOnce["getPlaylist p1"] = carGate
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        car("play/playlist/p1")
        ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
        val pageGate = CompletableDeferred<Unit>()
        service.beforeNamedStart = { pageGate.await() }
        val listB = List(4) { Song(id = "b$it", title = "B $it") }
        val tapped = SystemClock.elapsedRealtime()
        app.graph.player.play(PlayerConnection.pageArgs("playlist:p2", 0, null, "Second", drawn = DrawnList(listB, null)))
        settle()
        carGate.countDown()
        Thread.sleep(500)
        settle()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        pageGate.complete(Unit)
        until("B played") { inside.player.queue.current()?.id == "b0" && inside.exo.playWhenReady }
        turns()
        assertEquals(tapped, started())
    }

    @Test
    fun playWithNothingLoadedIsTimedFromItsPress() {
        // Play with nothing loaded: the saved queue is waited for (here three seconds), then plays.
        val list = List(3) { Song(id = "r$it", title = "R $it") }
        app.graph.player.play(list, 0, "A list")
        until("the list played") { inside.player.queue.current()?.id == "r0" && inside.exo.playWhenReady }
        controller.pause()
        settle()
        turns()
        val gate = CompletableDeferred<Unit>()
        service.resumptionWaited = { gate.await() }
        val headset = androidx.media3.session.MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            "com.example.car", 4_321, 10_123, androidx.media3.session.MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, true,
        )
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        // (Media3 asks the command first, then resumes.)
        inside.callback.onPlayerCommandRequest(inside.session, headset, androidx.media3.common.Player.COMMAND_PLAY_PAUSE)
        val pressed = SystemClock.elapsedRealtime()
        @Suppress("DEPRECATION")
        val resuming = inside.callback.onPlaybackResumption(inside.session, headset, true)
        settle()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        gate.complete(Unit)
        until("the resumption answered") { resuming.isDone }
        val answer = resuming.get()
        // (What Media3 does with the answer: the session's player is given it, and plays.)
        inside.player.setMediaItems(answer.mediaItems, answer.startIndex, answer.startPositionMs)
        inside.player.prepare()
        inside.player.play()
        until("it plays again") { inside.exo.playWhenReady }
        turns()
        assertEquals(pressed, started())
    }
}
