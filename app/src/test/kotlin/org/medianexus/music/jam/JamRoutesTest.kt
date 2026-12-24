package org.medianexus.music.jam

import android.app.Notification
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import androidx.media3.session.MediaLibraryService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.R
import org.medianexus.music.graph
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.playback.PlaybackService
import org.medianexus.music.playback.PlayerAim
import org.medianexus.music.playback.PlayerConnection
import org.medianexus.music.playback.RADIO_STATIONS
import org.medianexus.music.playback.Repeat
import org.medianexus.music.playback.StandInServer
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * In a Jam, every press on the app's screens goes to the Jam, or asks, or does nothing and says so:
 * never to this phone's own player, and never to a device this phone follows (JAM-P1, the plan's
 * section 6). Each is made with the host letting guests steer and not, and with this phone
 * following a PC and not; the whole class runs with one-host linking off and on.
 *
 * The playback service is real, with a queue of the person's own in it, paused, and the presses
 * reach it the way the screens' do.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class JamRoutesTest {
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    private val app = RuntimeEnvironment.getApplication()
    private lateinit var service: PlaybackService
    private lateinit var inside: PlaybackService.Inside
    private val server = StandInServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val said = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val player: PlayerConnection get() = app.graph.player
    private var ownLink: PhoneLink? = null

    private class Android : PlaybackService.Foreground {
        var inIt = false
        override fun isIn() = inIt
        override fun enter(notification: Notification) { inIt = true }
        override fun leave() { inIt = false }
    }

    @Before
    fun start() {
        org.medianexus.music.sync.InStepBuild.forTests = true
        kotlinx.coroutines.runBlocking { app.graph.session.restored() }
        server.start()
        server.signIn(app)
        service = Robolectric.buildService(PlaybackService::class.java).create().get()
        service.foreground = Android()
        inside = service.inside()
        shadowOf(app).setComponentNameAndServiceForBindService(
            ComponentName(app, PlaybackService::class.java),
            service.onBind(Intent(MediaLibraryService.SERVICE_INTERFACE)),
        )
        settle()
        inside.player.play(List(4) { Song(id = "s$it", title = "Song $it", artist = "Own", duration = 200) }, 1, "Own list", playNow = false)
        val controllers = inside.session.connectedControllers.size
        player.connect()
        until("the screens are connected") { inside.session.connectedControllers.size > controllers && player.song.value?.id == "s1" }
        ownLink = player.phoneLink
        scope.launch(Dispatchers.Unconfined) { app.graph.toasts.shown.collect { said += it } }
    }

    @After
    fun stop() {
        player.jams = JamSide()
        player.phoneLink = ownLink
        scope.cancel()
        player.release()
        service.onDestroy()
        settle()
        server.stop()
        org.medianexus.music.sync.InStepBuild.forTests = null
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(what: String, done: () -> Boolean) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!done()) {
            settle()
            check(System.nanoTime() < limit) { "not within thirty seconds: $what" }
            Thread.sleep(5)
        }
        settle()
    }

    /** Time for whatever is on its way through other threads to have arrived. */
    private fun moment() = repeat(30) { settle(); Thread.sleep(5) }

    /** A followed PC that would take a start and every press. */
    private inner class Followed(inJam: () -> Boolean = { false }) {
        val events = LinkedBlockingQueue<JsonObject>()
        private val idle = Json.parseToJsonElement("""{"effects":[],"snapshot":{
            "routing":{"steering":true},"route_handle":3,"route_target":1,"controls_remote":true,"steering":"Den",
            "selected":{"device":8,"place":"den","line":{"account_generation":1,"line_generation":2}},"selected_row":1,
            "route_actions":[[1,1,1,1,1,2,4,1,1,1,1,1,1,1,1]]}}""").jsonObject
        val link = PhoneLink(scope, { true }, {}, { emptyMap() }, nativeTurn = { input, _ ->
            (input["event"] as? JsonObject)?.takeIf { event -> PRESSES.any { it in event } }?.let(events::add)
            idle
        }, inJam = inJam)

        init {
            link.open(1, {}, {})
            link.ingress(Json.parseToJsonElement(
                """{"line":{"effects":[{"ready":{"line":{"account_generation":1,"line_generation":2},"ready":{"places":[{"device":8,"place":"den"}]}}}]},"link_ready":true,"link_pause_reader":false}""",
            ).jsonObject)
            link.wake()
            until("the PC is followed") { link.startTarget() != null }
        }
    }

    /** What this phone's own player holds: nothing here may change it. */
    private fun own() = listOf(
        inside.player.queue.current()?.id, inside.exo.mediaItemCount, inside.exo.playWhenReady, inside.exo.currentPosition,
        inside.exo.shuffleModeEnabled, inside.exo.repeatMode, player.queue.value.uids,
    )

    /** Each case: the host lets guests steer or not, this phone follows a PC or not. */
    private fun inEach(first: Jam? = null, check: (jam: StandInJam, what: String) -> Unit) {
        val jams = if (first != null) listOf(first) else listOf(JamStandIns.on, JamStandIns.offJam)
        for (following in listOf(false, true)) for (jam in jams) {
            val link = StandInJam(JamStandIns.inJam(jam), clock = { 0 })
            val followed = if (following) Followed() else null
            player.phoneLink = followed?.link ?: ownLink
            player.jams = JamSide(MutableStateFlow(link))
            said.clear()
            val before = own()
            val what = "steering ${jam.steering}, following $following"
            check(link, what)
            moment()
            assertEquals("this phone's own player ($what)", before, own())
            assertNull("the followed PC was sent something ($what)", followed?.events?.poll())
        }
    }

    private val changed get() = app.getString(R.string.host_transport_changed)
    private val jamAim = PlayerAim.Jam(JamStandIns.on.song!!.song)

    @Test
    fun thePlayersControlsGoToTheJamAndNowhereElse() = inEach { jam, what ->
        player.playPause(jamAim, wasPlaying = true)
        player.playPause(jamAim, wasPlaying = false)
        player.next(jamAim)
        player.previous(jamAim)
        player.seek(61_000, jamAim)
        player.setShuffle(true, jamAim)
        player.cycleRepeat(jamAim, wasRepeat = Repeat.ALL)
        assertEquals(what, listOf(
            Press.Pause, Press.Play, Press.Skip, Press.Back, Press.Seek(jamAim.song!!, 61_000), Press.Shuffle(true), Press.Repeat(Repeat.ONE),
        ), jam.presses.toList())
        assertEquals(what, emptyList<String>(), said.toList())
    }

    @Test
    fun aPressOnAPlayerPaintedBeforeTheJamBeganDoesNothingAndSaysSo() = inEach { jam, what ->
        for (aim in listOf(PlayerAim.Here(player.queue.value), PlayerAim.Steered(1, 11), PlayerAim.Host(JsonPrimitive(8), 11))) {
            val presses = listOf<() -> Unit>(
                { player.playPause(aim, wasPlaying = false) }, { player.next(aim) }, { player.previous(aim) }, { player.seek(5_000, aim) },
                { player.setShuffle(true, aim) }, { player.setRepeat(Repeat.ONE, aim) }, { player.cycleRepeat(aim, Repeat.OFF) },
                { player.queueSongs(listOf(Song(id = "x")), next = false, aim) { said += "added" } },
                { player.linkedControl(JsonPrimitive("next"), aim) },
            )
            for ((index, press) in presses.withIndex()) {
                said.clear()
                press()
                moment()
                assertEquals("press $index on $aim ($what)", listOf(changed), said.toList())
            }
        }
        assertEquals(what, emptyList<Press>(), jam.presses.toList())
    }

    @Test
    fun anEditOfTheOwnQueueDuringAJamDoesNothingAndSaysSo() = inEach { jam, what ->
        val queue = player.queue.value
        val uid = queue.uids[1]
        for (edit in listOf<() -> Unit>(
            { player.move(uid, null, queued = true, queue) }, { player.remove(uid, queue) },
            { player.clear(queued = false, queue) }, { player.jump(uid, queue) },
        )) {
            said.clear()
            edit()
            moment()
            assertEquals(what, listOf(changed), said.toList())
        }
        assertEquals(what, emptyList<Press>(), jam.presses.toList())
    }

    @Test
    fun aPressOnAJamThatIsOverDoesNothingAndSaysSo() {
        for (over in listOf(JamStandIns.named("ended")!!, JamStandIns.door, null)) {
            val link = over?.let { StandInJam(it, clock = { 0 }) }
            player.jams = JamSide(MutableStateFlow(link))
            val before = own()
            for (press in listOf<() -> Unit>(
                { player.playPause(jamAim, wasPlaying = false) }, { player.next(jamAim) }, { player.seek(1_000, jamAim) },
                { player.setShuffle(true, jamAim) }, { player.setRepeat(Repeat.ONE, jamAim) },
                { player.queueSongs(listOf(Song(id = "x")), next = true, jamAim) { said += "added" } },
            )) {
                said.clear()
                press()
                moment()
                assertEquals(listOf(changed), said.toList())
            }
            assertEquals(before, own())
            assertEquals(emptyList<Press>(), link?.presses.orEmpty().toList())
        }
    }

    @Test
    fun aSongChosenOnTheOwnPagesIsAskedOfTheJam() = inEach { jam, what ->
        val songs = listOf(Song(id = "a", title = "Harbour Song", artist = "Harbour Lights"), Song(id = "b", title = "Tin Roof", artist = "Ada Quill"))
        player.play(songs, 1, "An album", "album:al-1")
        until("the song is asked for ($what)") { jam.presses.isNotEmpty() }
        val press = jam.presses.single() as Press.Own
        assertEquals(Triple("Tin Roof", "Ada Quill", When.NOW), Triple(press.title, press.artist, press.at))
        assertNull(what, player.jams.question.value)
    }

    @Test
    fun theOwnPlayerIsPausedAndSaysWhenThatIsDone() {
        inside.exo.play()
        until("it plays") { inside.exo.playWhenReady }
        val done = java.util.concurrent.atomic.AtomicInteger()
        var held: Boolean? = null
        player.pauseOwn { held = inside.exo.playWhenReady; done.incrementAndGet() }
        until("done") { done.get() > 0 }
        moment()
        assertEquals(1, done.get())
        assertEquals("said before it was paused", false, held)
        assertEquals(false, inside.exo.playWhenReady)
    }

    @Test
    fun aSongTappedInSearchIsAskedOfTheJamAlthoughItStartsARadioOutsideIt() = inEach { jam, what ->
        player.playRadio(Song(id = "b", title = "Tin Roof", artist = "Ada Quill"), "Tin Roof radio", tapped = true)
        until("the song is asked for ($what)") { jam.presses.isNotEmpty() }
        val press = jam.presses.single() as Press.Own
        assertEquals(Triple("Tin Roof", "Ada Quill", When.NOW), Triple(press.title, press.artist, press.at))
        assertNull(what, player.jams.question.value)
    }

    @Test
    fun aListAStationAndARadioAskFirstAndStayMeansNothing() = inEach { jam, what ->
        val songs = List(3) { Song(id = "a$it", title = "Listed $it") }
        for (start in listOf<() -> Unit>(
            { player.play(songs, 0, "An album", "album:al-1", anyStart = true) },
            { player.play(songs, 0, "An album", "album:al-1", shuffle = true, anyStart = true) },
            { player.play(listOf(Song(id = "radio:1", title = "Night Wave", radioUrl = "https://radio.example.org/1")), 0, "Radio", RADIO_STATIONS) },
            { player.playRadio(Song(id = "a1", title = "Listed 1"), "Listed 1 radio") },
        )) {
            start()
            moment()
            assertNotNull("asked ($what)", player.jams.question.value)
            player.jams.stay()
            assertNull(player.jams.question.value)
        }
        assertEquals(what, emptyList<Press>(), jam.presses.toList())
    }

    @Test
    fun leaveAndPlayLeavesAndPlaysTheListOnThisPhone() {
        for (following in listOf(false, true)) {
            val jam = StandInJam(JamStandIns.inJam(JamStandIns.on), clock = { 0 })
            val followed = if (following) Followed() else null
            player.phoneLink = followed?.link ?: ownLink
            player.jams = JamSide(MutableStateFlow(jam))
            val name = "Listed $following"
            player.play(List(3) { Song(id = "$following$it", title = "$name $it", duration = 200) }, 0, name, "album:$following", anyStart = true)
            moment()
            player.jams.leaveAndPlay()
            until("the list plays here (following $following)") { player.queue.value.context == name && inside.exo.playWhenReady }
            assertEquals(listOf<Press>(Press.Leave), jam.presses.toList())
            assertNull(followed?.events?.poll())
        }
    }

    @Test
    fun addingFromTheOwnPagesIsAskedOfTheJamOneSongAtATime() = inEach { jam, what ->
        val one = Song(id = "a", title = "Harbour Song", artist = "Harbour Lights")
        val never = { said += "added" }
        player.queueSongs(listOf(one), next = false, jamAim) { never() }
        player.queueSongs(listOf(one), next = true, jamAim) { never() }
        assertEquals(what, listOf(When.LATER, When.NEXT), jam.presses.map { (it as Press.Own).at })
        assertEquals(what, emptyList<String>(), said.toList())
        player.queueSongs(listOf(one, Song(id = "b")), next = true, jamAim) { never() }
        moment()
        assertEquals(what, 2, jam.presses.size)
        assertEquals(what, listOf("Add songs to a Jam one at a time."), said.toList())
        // A collection's songs are looked up first, whatever this phone follows.
        var found = 0
        player.findQueueSongs(jamAim, { listOf(one) }, { said += "moved" }) { found = it.size }
        until("looked up ($what)") { found == 1 }
    }

    @Test
    fun playOnThisPhoneStartsItAndLeavesTheJam() {
        for (press in listOf<Pair<String, () -> Unit>>(
            "ownPlay" to { player.ownPlay() },
            "playHere" to { player.playHere(listOf(Song(id = "h", title = "Here", duration = 200)), 0, "Here") },
        )) {
            inside.exo.pause()
            settle()
            val jam = StandInJam(JamStandIns.inJam(JamStandIns.on), clock = { 0 })
            player.jams = JamSide(MutableStateFlow(jam))
            press.second()
            until("${press.first} starts this phone") { inside.exo.playWhenReady }
            assertEquals(press.first, listOf<Press>(Press.Leave), jam.presses.toList())
        }
    }

    @Test
    fun nothingIsRoutedToAFollowedPcInAJam() {
        // A start, and the volume keys (which follow `target`): this phone's own in a Jam.
        var inJam = false
        val followed = Followed { inJam }
        assertNotNull(followed.link.target())
        inJam = true
        assertNull(followed.link.startTarget())
        assertNull(followed.link.target())
        inJam = false
        assertNotNull("followed again after the Jam", followed.link.target())
    }

    /** The app with core's own machine in it, on a line to a door on this machine: this phone's
     *  player as `Graph` joins the two. */
    private fun withTheRealOne(visit: (door: JamDoor, link: JamLink) -> Unit) {
        assertNull("no Jam in the app by itself", app.graph.jams.link.value)
        val door = JamDoor()
        val http = door.trusting(org.medianexus.music.nexus.jamHttp())
        // (A clock that goes: Android's stands still here, and with it the wait for another line.)
        val desk = JamDesk({ what, heard -> org.medianexus.music.nexus.JamLine(http, what, heard) }, { 1_000_000 + System.nanoTime() / 1_000_000 }, app.graph::pauseForJam)
        val told = scope.launch(Dispatchers.Unconfined) { app.graph.sounding.collect { desk.sounds(it) } }
        try {
            desk.account("Ash")
            until("a machine") { desk.link.value != null }
            InTheApp.link(app).value = desk.link.value
            visit(door, desk.link.value!!)
        } finally {
            told.cancel()
            InTheApp.set(app, "off")
            desk.account(null)
            until("nobody's") { desk.link.value == null }
            door.close()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    private fun JamLink.at(stage: Stage) = until("$stage") { shown.value.stage == stage }

    @Test
    fun theOwnMusicPausesAsTheJamBeginsNotBeforeAndIsNeverStartedAgain() = withTheRealOne { door, link ->
        fun plays(at: String) { moment(); assertTrue("still playing at $at", inside.exo.playWhenReady) }
        fun paused(at: String) {
            moment()
            assertTrue("still paused at $at", !inside.exo.playWhenReady)
            assertEquals("its queue is kept", "p0", inside.player.queue.current()?.id)
        }
        player.playHere(List(3) { Song(id = "p$it", title = "Playing $it", duration = 200) }, 0, "Playing")
        until("the own music plays") { inside.exo.playWhenReady && app.graph.sounding.value }
        plays("the door")
        link.press(Press.Join("no link", "Ash"))
        until("refused") { link.shown.value.door.linkWrong != null }
        plays("a refusal")
        link.press(Press.Join(door.link, "Ash"))
        link.at(Stage.JOINING)
        val guest = door.guest()
        plays("joining")
        guest.welcome()
        link.at(Stage.IN)
        until("the own music paused") { !inside.exo.playWhenReady }
        paused("in it")
        assertEquals("its own pause does not throw anybody out", Stage.IN, link.shown.value.stage)
        guest.cut()
        until("the line is lost") { link.shown.value.jam?.line != Line.STEADY }
        paused("a lost line")
        val again = door.guest()
        again.welcome()
        until("in again") { link.shown.value.jam?.line == Line.STEADY }
        paused("in again")
        again.says(JamDoor.over("ended"))
        until("over") { link.shown.value.stage != Stage.IN }
        paused("the end")
    }

    /** By whatever way: the screens are not in this at all, as with the headset or the car. */
    @Test
    fun joinedWhilePlayingStaysInAndTheOwnMusicPlayedAgainLeaves() = withTheRealOne { door, link ->
        player.playHere(List(3) { Song(id = "p$it", title = "Playing $it", duration = 200) }, 0, "Playing")
        repeat(3) { time ->
            until("the own music plays ($time)") { inside.exo.playWhenReady && app.graph.sounding.value }
            link.press(Press.Join(door.link, "Ash"))
            val guest = door.guest()
            guest.welcome()
            link.at(Stage.IN)
            until("the own music paused ($time)") { !inside.exo.playWhenReady && !app.graph.sounding.value }
            repeat(3) { moment() }
            assertEquals("in, $time", Stage.IN, link.shown.value.stage)
            inside.exo.play()
            link.at(Stage.DOOR)
            moment()
            assertTrue("and it plays on, $time", inside.exo.playWhenReady)
        }
    }

    /** The switch is the person's word; their own server out of reach is not. */
    @Test
    fun offlineModeLeavesTheJamAndTheOwnServerOutOfReachDoesNot() {
        try {
            for ((before, leaves) in listOf("steering" to true, "reconnecting" to true, "joining" to true, "ended" to false, "door" to false)) {
                InTheApp.set(app, "off")
                InTheApp.set(app, before)
                val jam = app.graph.jams.link.value as StandInJam
                // (Said again at each look: an answer still on its way puts the server back within reach.)
                until("out of reach") { app.graph.watch.noNetwork(); app.graph.watch.state.value.offline }
                moment()
                assertEquals("$before, out of reach", emptyList<Press>(), jam.presses.toList())
                app.graph.settings.update { it.copy(offline = true) }
                if (leaves) until("$before: Leave") { jam.presses.isNotEmpty() }
                moment()
                assertEquals("$before, offline mode", if (leaves) listOf<Press>(Press.Leave) else emptyList(), jam.presses.toList())
                app.graph.settings.update { it.copy(offline = false) }
                moment()
                assertEquals("$before, on again", if (leaves) 1 else 0, jam.presses.size)
            }
        } finally {
            app.graph.settings.update { it.copy(offline = false) }
            InTheApp.set(app, "off")
        }
    }

    private companion object {
        val PRESSES = listOf("play", "steer_control", "host_control", "queue_songs", "play_here", "hardware_volume")
    }
}
