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
    @Volatile private var following = true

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

    /** A link to "Den", which is playing, for as long as [following]. */
    private fun stoodInFor(): PhoneLink {
        val line = """{"account_generation":1,"line_generation":2}"""
        val song = """"controls_remote": true, "remote_preview": {"title": "Bridge Street", "artist": "Fable"},
            "remote_summary": {"handle": 5, "playing": true}, "shown": {"playing": true, "waiting": false, "words": ""}"""
        val made = PhoneLink(scope, { true }, {}, { emptyMap() }, oneHost = oneHost, nativeTurn = { _, _ ->
            buildJsonObject {
                put("snapshot", Json.parseToJsonElement(when {
                    !following -> if (oneHost) """{"host": {"shown": "nobody"}}""" else "{}"
                    oneHost -> """{"host": {"shown": {"there": {"device": 8}}, "host_name": "Den"}, $song}"""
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

    private fun follow(on: Boolean) {
        following = on
        link.wake()
        waitFor("following is $on") { followed() == on }
        frames()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> playerSays(field: String, value: T) {
        (PlayerConnection::class.java.getDeclaredField(field).apply { isAccessible = true }.get(app.graph.player) as MutableStateFlow<T>).value = value
        frames(600)
    }

    /** What the screens hear of this phone's own player when the screen goes off and on again. */
    private fun screenOffAndOn() {
        playerSays("reportedNow", false)
        playerSays("reportedNow", true)
    }

    private fun frames(millis: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    private fun waitFor(what: String, seen: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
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
        return roots(decor).onEach { it.measureAndLayoutForTest() }.flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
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
        val opens = app.getString(R.string.open_now_playing)
        fun mini() = nodes().firstOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.label == opens }
        waitFor("the mini player") { mini() != null }
        mini()!!.config[SemanticsActions.OnClick].action!!.invoke()
        waitFor("Now Playing opens") { nowPlayingIsOpen() }
        frames(600)
    }

    @Test
    fun followingWithNothingOfItsOwnTheScreenOffAndOnLeavesNowPlayingOpen() {
        follow(true)
        openNowPlaying()
        repeat(2) {
            screenOffAndOn()
            assertTrue("following still", followed())
            assertTrue("Now Playing is still open on the followed device's song", nowPlayingIsOpen())
        }
    }

    @Test
    fun followingWhenItsOwnSongGoesNowPlayingStaysOpen() {
        playerSays<Song?>("currentSong", Song("own", "Own Song"))
        follow(true)
        openNowPlaying()
        playerSays("reportedNow", true)
        assertTrue(nowPlayingIsOpen())
        playerSays<Song?>("currentSong", null)
        assertTrue("what it shows is the followed device's song", nowPlayingIsOpen())
    }

    @Test
    fun onceNoLongerFollowingTheRuleForItsOwnPlayerIsAsItWas() {
        follow(true)
        openNowPlaying()
        playerSays("reportedNow", false)
        follow(false)
        assertTrue("nothing is known yet of this phone's own player", nowPlayingIsOpen())
        playerSays("reportedNow", true)
        assertFalse("its own player has no song, and nothing is followed", nowPlayingIsOpen())
    }

    @Test
    fun notFollowingItClosesWhenItsOwnSongGoes() {
        playerSays<Song?>("currentSong", Song("own", "Own Song"))
        follow(false)
        openNowPlaying()
        playerSays("reportedNow", true)
        assertTrue("open on its own song", nowPlayingIsOpen())
        playerSays<Song?>("currentSong", null)
        assertFalse("its own player has no song", nowPlayingIsOpen())
    }
}
