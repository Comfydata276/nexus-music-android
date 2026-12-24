package org.medianexus.music.ui.shell

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.R
import org.medianexus.music.core.CoreHttp
import org.medianexus.music.graph
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.BackendStandIn
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.playback.PlaybackService
import org.medianexus.music.playback.PlayerConnection
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.link.another
import org.medianexus.music.ui.link.oneHost
import org.medianexus.music.ui.parts.LocalToasts
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * Now Playing closes once this phone's own player says it has no song. While the phone follows
 * another device, Now Playing shows that device's song, and what this phone's own player holds
 * says nothing about it: switching the screen off and on closed it (PHONE-FIX2, H).
 *
 * The whole app signed in; the link is a stand-in whose turns say what the test says, and the
 * player's word is set where [PlayerConnection] keeps it (there is no player service here).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NowPlayingWhileFollowingTest {
    @get:Rule val composeAwake = ComposeAwake()
    @get:Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val linkField = app.graph.javaClass.getDeclaredField("phoneLink").apply { isAccessible = true }
    private var original: Any? = null
    private var screen: ActivityController<ComponentActivity>? = null
    private lateinit var link: PhoneLink
    /** What the link says: Den plays, nobody does, or (its line down) it doesn't know yet. */
    private enum class Word { DEN, NOBODY, NOT_YET }
    @Volatile private var word = Word.DEN

    @Before
    fun start() {
        CoreHttp.dress = { it.addInterceptor { throw java.io.IOException("no public services in this test") } }
        standIn.start()
        runBlocking { app.graph.session.restored() }
        shadowOf(app).declareComponentUnbindable(android.content.ComponentName(app, PlaybackService::class.java))
        standIn.signIn(app)
        original = linkField.get(app.graph)
        link = stoodInFor()
        linkField.set(app.graph, link)
        app.graph.player.phoneLink = link
        app.graph.front.value = true
        app.graph.resumed.value = true
    }

    @After
    fun stop() {
        app.graph.resumed.value = false
        app.graph.front.value = false
        screen?.let { runCatching { it.pause().stop().destroy() } }
        frames(100)
        linkField.set(app.graph, original)
        app.graph.player.phoneLink = original as PhoneLink?
        scope.cancel()
        CoreHttp.dress = {}
        runCatching { app.graph.nexus?.stop() }
        standIn.stop()
    }

    /** A link to "Den", which is playing, for as long as [word] says so. */
    private fun stoodInFor(): PhoneLink {
        val line = """{"account_generation":1,"line_generation":2}"""
        // (Its whole player, not the short word of a new song: only then is the seek bar drawn.)
        val song = """"controls_remote": true, "remote": {"handle": 5, "position_ms": 9000, "view": {
            "against": {"queue_number": 9, "at": {"generation": 1, "minute": 1}}, "pending": false, "stale": false,
            "player": {"playing": true, "full": {"shuffle": false, "now": {"id": "bridge", "title": "Bridge Street", "artist": "Fable", "duration": 200},
                "queue": [{"id": "lantern", "title": "Lantern Row", "artist": "Fable", "duration": 180}, {"id": "tin", "title": "Tin Roof", "artist": "Fable", "duration": 190}]}}}},
            "shown": {"playing": true, "waiting": false, "words": ""}"""
        val made = PhoneLink(scope, { true }, {}, { emptyMap() }, oneHost = oneHost, nativeTurn = { _, _ ->
            buildJsonObject {
                put("snapshot", Json.parseToJsonElement(when {
                    word != Word.DEN -> if (oneHost) """{"host": {"judging": "${if (word == Word.NOBODY) "yes" else "waiting"}", "shown": "nobody"}}""" else "{}"
                    oneHost -> """{"host": {"judging": "yes", "shown": {"there": {"device": 8}}, "host_name": "Den"}, $song}"""
                    else -> """{"routing": {"steering": true}, "route_handle": 3, "route_target": 1, "steering": "Den",
                        "selected_row": 1, "selected": {"device": 8, "place": "den", "line": $line}, $song}"""
                }).jsonObject)
            }
        })
        made.open(1, {}, {})
        made.ingress(Json.parseToJsonElement(
            """{"line":{"effects":[{"ready":{"line":$line,"ready":{"places":[{"device":8,"place":"den"}]}}}]},"link_ready":true,"link_pause_reader":false}""",
        ).jsonObject)
        return made
    }

    private fun followed() = if (oneHost) link.host.value?.another == true else link.state.value?.steering != null

    private fun linkSays(what: Word) {
        word = what
        link.wake()
        // (What it shows, not the number of its turn: a wake joins one that is queued already.)
        waitFor("the link says $what") {
            followed() == (what == Word.DEN) && link.state.value != null && (!oneHost || link.host.value?.judged == (what != Word.NOT_YET))
        }
        frames()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> playerSays(field: String, value: T) {
        (PlayerConnection::class.java.getDeclaredField(field).apply { isAccessible = true }.get(app.graph.player) as MutableStateFlow<T>).value = value
        frames(600)
    }

    /** Out of sight the screens let go of the player, and what it said is no longer its word. */
    private fun screenOff() {
        screen!!.pause().stop()
        playerSays("reportedNow", false)
    }

    private fun screenOn() {
        screen!!.start().resume()
        frames()
    }

    /** Connected again, the player says what it holds. */
    private fun thePlayerReports() = playerSays("reportedNow", true)

    private fun frames(millis: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    private fun waitFor(what: String, seconds: Long = 8, seen: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (!seen()) {
            if (System.nanoTime() > deadline) throw AssertionError("$what: not so; there is ${nodes().flatMap(::says).distinct().take(60)}")
            frames(50)
            Thread.sleep(10)
        }
    }

    private fun nodes(): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        fun roots(view: View): List<ViewRootForTest> = when (view) {
            is ViewRootForTest -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
            else -> emptyList()
        }
        val decor = screen?.get()?.window?.decorView ?: return emptyList()
        // (The queue is a sheet, in a window of its own.)
        val sheets = ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return (listOf(decor) + sheets).flatMap(::roots).onEach { it.measureAndLayoutForTest() }.flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
    }

    private fun says(node: SemanticsNode): List<String> = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    private fun nowPlayingIsOpen() = nodes().any { app.getString(R.string.close_now_playing) in says(it) }

    /** The whole app, and Now Playing opened from the mini player. */
    private fun openNowPlaying() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        screen = controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) { CompositionLocalProvider(LocalToasts provides app.graph.toasts) { Shell(app.graph) } }
        }
        frames()
        openFromTheMiniPlayer()
    }

    private fun openFromTheMiniPlayer() {
        val opens = app.getString(R.string.open_now_playing)
        fun mini() = nodes().firstOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.label == opens }
        waitFor("the mini player") { mini() != null }
        mini()!!.config[SemanticsActions.OnClick].action!!.invoke()
        waitFor("Now Playing opens") { nowPlayingIsOpen() }
        frames(600)
    }

    private fun sees(text: String) = nodes().any { text in says(it) }
    private val nothing = app.getString(R.string.nothing_playing)

    @Test
    fun followingWithNothingOfItsOwnTheScreenOffAndOnLeavesNowPlayingOpen() {
        linkSays(Word.DEN)
        openNowPlaying()
        repeat(2) {
            screenOff()
            screenOn()
            thePlayerReports()
            assertTrue("following still", followed())
            assertTrue("Now Playing is still open on the followed device's song", nowPlayingIsOpen())
        }
    }

    @Test
    fun followingWhenItsOwnSongGoesNowPlayingStaysOpen() {
        playerSays<Song?>("currentSong", Song("own", "Own Song"))
        linkSays(Word.DEN)
        openNowPlaying()
        thePlayerReports()
        assertTrue(nowPlayingIsOpen())
        playerSays<Song?>("currentSong", null)
        assertTrue("what it shows is the followed device's song", nowPlayingIsOpen())
    }

    /** Away for more than the ten seconds the last host is held, the phone comes back with its
     *  line down: "nobody" then is not the server's word. */
    private fun backBeforeTheLink() {
        assumeTrue("steering is this phone's own choice, and is kept while the line is down", oneHost)
        linkSays(Word.DEN)
        openNowPlaying()
        screenOff()
        linkSays(Word.NOT_YET)
        screenOn()
        showsWhatItShowed()
        thePlayerReports()
        assertTrue("open while it is not known", nowPlayingIsOpen())
        showsWhatItShowed()
    }

    /** The followed device's song still, and nothing to press that would steer nobody. */
    private fun showsWhatItShowed() {
        assertTrue("its song", sees("Bridge Street"))
        assertFalse(sees(nothing))
        // (The mini player under Now Playing has no song to show, so these are Now Playing's.)
        val pressable = nodes().filter { it.config.getOrNull(SemanticsActions.OnClick) != null && !it.config.contains(SemanticsProperties.Disabled) }.flatMap(::says)
        for (control in listOf(R.string.play, R.string.pause, R.string.next, R.string.previous, R.string.shuffle, R.string.repeat)) {
            assertFalse("${app.getString(control)} can't be pressed", app.getString(control) in pressable)
        }
        assertTrue("they are there, greyed", nodes().any { app.getString(R.string.next) in says(it) && it.config.contains(SemanticsProperties.Disabled) })
        assertFalse("the seek bar can't be moved", seekBar().config.contains(SemanticsActions.SetProgress))
    }

    /** Now Playing's bar; it offers its own "set progress" only while it takes a drag or a tap. */
    private fun seekBar() = nodes().single { app.getString(R.string.seek) in says(it) }

    @Test
    fun thePlayerHeardBeforeTheLinkIsBackClosesNothing() {
        backBeforeTheLink()
        linkSays(Word.DEN)
        frames(1_000)
        assertTrue(nowPlayingIsOpen())
        assertTrue("the followed device's song", sees("Bridge Street"))
        assertFalse(sees(nothing))
        assertTrue("the seek bar can be moved again", seekBar().config.contains(SemanticsActions.SetProgress))
    }

    // ---- The queue over it --------------------------------------------------------------------

    private val noQueue = app.getString(R.string.queue_nothing)

    /** Now Playing open on Den's song, and the queue over it, as the phone comes back before its link. */
    private fun queueOpenBeforeTheLink() {
        assumeTrue("steering is this phone's own choice, and is kept while the line is down", oneHost)
        linkSays(Word.DEN)
        openNowPlaying()
        nodes().last { app.getString(R.string.queue) in says(it) && it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        waitFor("the queue") { sees("Lantern Row") && sees("Tin Roof") }
        assertTrue("its songs can be pressed", pressable("Lantern Row"))
        assertTrue("and moved", steps("Lantern Row") > 0)
        assertTrue("and cleared", pressable(app.getString(R.string.clear)))
        screenOff()
        linkSays(Word.NOT_YET)
        screenOn()
    }

    private fun rowsOf(text: String) = nodes().filter { text in says(it) }
    private fun pressable(text: String) = rowsOf(text).any { it.config.getOrNull(SemanticsActions.OnClick) != null && !it.config.contains(SemanticsProperties.Disabled) }
    private fun steps(title: String) = rowsOf(title).sumOf { it.config.getOrNull(SemanticsActions.CustomActions).orEmpty().size }

    private fun theQueueShowsWhatItShowed() {
        assertFalse("it does not say that nothing is playing", sees(noQueue))
        for (song in listOf("Bridge Street", "Lantern Row", "Tin Roof")) {
            assertTrue(song, sees(song))
            assertFalse("$song can't be pressed", pressable(song))
            assertTrue("nor moved, nor taken out ($song)", steps(song) == 0)
        }
        assertFalse("nor can they be cleared", pressable(app.getString(R.string.clear)))
    }

    @Test
    fun theQueueShowsWhatItShowedUntilTheLinkIsBackAndTakesNoPress() {
        queueOpenBeforeTheLink()
        theQueueShowsWhatItShowed()
        thePlayerReports()
        theQueueShowsWhatItShowed()
        linkSays(Word.DEN)
        frames(1_000)
        assertFalse(sees(noQueue))
        assertTrue("its songs can be pressed again", pressable("Lantern Row"))
        assertTrue("and moved", steps("Lantern Row") > 0)
        assertTrue("and cleared", pressable(app.getString(R.string.clear)))
    }

    @Test
    fun withNobodyPlayingTheQueueSaysSoOnceTheLinkHas() {
        queueOpenBeforeTheLink()
        thePlayerReports()
        theQueueShowsWhatItShowed()
        linkSays(Word.NOBODY)
        waitFor("the queue says so") { sees(noQueue) }
        assertFalse(sees("Lantern Row"))
    }

    @Test
    fun leftAgainBeforeTheLinkIsBackItIsStillOpenTheNextTime() {
        backBeforeTheLink()
        screenOff()
        // (Longer than the link is given.)
        frames(11_000)
        Thread.sleep(11_000)
        screenOn()
        assertTrue("not closed out of sight", nowPlayingIsOpen())
        thePlayerReports()
        assertTrue("open while it is still not known", nowPlayingIsOpen())
        linkSays(Word.DEN)
        assertTrue(nowPlayingIsOpen())
    }

    @Test
    fun backWithNobodyPlayingItClosesOnceTheLinkSaysSo() {
        backBeforeTheLink()
        linkSays(Word.NOBODY)
        waitFor("Now Playing closes") { !nowPlayingIsOpen() }
    }

    @Test
    fun backWithALinkThatNeverComesItClosesAllTheSame() {
        backBeforeTheLink()
        waitFor("Now Playing closes", seconds = 14) { !nowPlayingIsOpen() }
        // As when it closed at once: it stays closed, and once the link is there it is opened by hand.
        linkSays(Word.DEN)
        frames(1_000)
        assertFalse(nowPlayingIsOpen())
        openFromTheMiniPlayer()
        assertTrue(sees("Bridge Street"))
        assertTrue("and can be pressed", nodes().any { app.getString(R.string.next) in says(it) && !it.config.contains(SemanticsProperties.Disabled) })
    }

    @Test
    fun withASongOfItsOwnNothingIsWaitedForAndItsOwnIsShown() {
        assumeTrue(oneHost)
        playerSays<Song?>("currentSong", Song("own", "Own Song"))
        linkSays(Word.DEN)
        openNowPlaying()
        assertTrue(sees("Bridge Street"))
        screenOff()
        linkSays(Word.NOT_YET)
        screenOn()
        thePlayerReports()
        assertTrue("as before", sees("Own Song"))
        assertTrue(nowPlayingIsOpen())
        playerSays<Song?>("currentSong", null)
        assertFalse("its own player has no song", nowPlayingIsOpen())
    }

    @Test
    fun followingThatEndsInSightSaysNothingIsPlayingAndTheNextScreenOffAndOnClosesIt() {
        linkSays(Word.DEN)
        openNowPlaying()
        thePlayerReports()
        assertTrue(sees("Bridge Street"))
        linkSays(Word.NOBODY)
        frames(1_000)
        assertTrue("not closed under the finger, as before", nowPlayingIsOpen())
        assertTrue("and it says so", sees(nothing))
        assertFalse(sees("Bridge Street"))
        screenOff()
        screenOn()
        assertTrue("nothing is known yet of this phone's own player", nowPlayingIsOpen())
        thePlayerReports()
        assertFalse("its own player has no song, and nothing is followed", nowPlayingIsOpen())
    }

    @Test
    fun notFollowingItClosesWhenItsOwnSongGoes() {
        playerSays<Song?>("currentSong", Song("own", "Own Song"))
        linkSays(Word.NOBODY)
        openNowPlaying()
        thePlayerReports()
        assertTrue("open on its own song", nowPlayingIsOpen())
        playerSays<Song?>("currentSong", null)
        assertFalse("its own player has no song", nowPlayingIsOpen())
    }
}
