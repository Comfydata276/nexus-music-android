package org.medianexus.music.ui.link

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.BuildConfig
import org.medianexus.music.App
import org.medianexus.music.graph
import org.medianexus.music.playback.Steered
import org.medianexus.music.ui.link.HostFixtures as F
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.player.MiniPlayerFace
import org.medianexus.music.ui.player.SeekBar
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
import org.robolectric.android.controller.ActivityController

/**
 * The one-host screens (design D2 3.1) as TalkBack and a finger meet them: what the device
 * line and the rows say, what can be pressed, the offer for its own press, and the list
 * closing once the music has moved. Driven from fixtures, as P23's state will drive them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
class HostScreensTest {
    @get:Rule val composeAwake = ComposeAwake()
    /** Each test's activity ended after it, whatever happened, and what that leaves Compose to do
     *  run (K4). Compose work still queued on the main looper when a test ends is dropped by
     *  Robolectric, and Compose's main dispatcher then waits for ever: nothing recomposes for every
     *  later test class in the same test process (RecapNoticeTest failed 14 of 14 that way). */
    private val made = mutableListOf<ActivityController<ComponentActivity>>()

    @After
    fun endActivities() {
        for (controller in made) runCatching { controller.close() }
        made.clear()
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
    }

    private fun frames(millis: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    private fun roots(view: View): List<ViewRootForTest> = when {
        view is ViewRootForTest -> listOf(view)
        view is ViewGroup -> (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)

    private fun nodes(view: View) = roots(view).flatMap { all(it.semanticsOwner.rootSemanticsNode) }

    private fun show(content: @Composable () -> Unit): ComponentActivity = openWindow(content).get()

    private fun openWindow(content: @Composable () -> Unit): ActivityController<ComponentActivity> {
        val window = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { made += it }
        window.get().setContent {
            // Inspection mode: a spinner is drawn still (see HostDeviceRow).
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalInspectionMode provides true) {
                NexusTheme(THEMES[0]) { content() }
            }
        }
        frames()
        return window
    }

    private val SemanticsNode.said get() = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    private fun List<SemanticsNode>.saying(words: String) = firstOrNull { node -> node.said.any { it == words } }
    private fun List<SemanticsNode>.starting(words: String) = firstOrNull { node -> node.said.any { it.startsWith(words) } }
    /** Can be pressed: an action, and not disabled. */
    private val SemanticsNode.clickable get() = config.getOrNull(SemanticsActions.OnClick) != null && !config.contains(SemanticsProperties.Disabled)
    private fun SemanticsNode.click() = config[SemanticsActions.OnClick].action!!.invoke()

    @Test
    fun theSwitchIsOffByDefault() {
        // About the build made without -PnexusOneHost, the default one. A build asked for with the
        // switch on is not that build, and this test has nothing to say of it: skipped there, so a
        // switch-on run that passes ends successful (pipeline review, Q1). scripts/gate checks that
        // this test ran and passed in its switch-off pass, so it cannot quietly stop running.
        assumeFalse("built with the one-host switch on, not the default", BuildConfig.NEXUS_ONE_HOST)
        assertFalse(BuildConfig.NEXUS_ONE_HOST)
        assertFalse(oneHost)
    }

    @Test
    fun theDeviceLineSaysWhereTheMusicPlaysAndOpensTheList() {
        var opened = 0
        val activity = show { PlayerDeviceLine(F.there, { opened++ }) }
        val line = nodes(activity.window.decorView).saying("Playing on STUDY-LAPTOP")
        assertNotNull("the line is read as where the music plays", line)
        assertEquals(Role.Button, line!!.config.getOrNull(SemanticsProperties.Role))
        assertEquals("Choose where the music plays", line.config[SemanticsActions.OnClick].label)
        line.click()
        assertEquals(1, opened)
    }

    @Test
    fun theHeldDeviceLineOpensTheSameDevicesPane() {
        val link = FakeLink(F.held)
        val open = mutableStateOf(false)
        val window = openWindow {
            if (open.value) HostDevicesPane(link, "Wren (wren@example.org)") {}
            else PlayerDeviceLine(F.held, { open.value = true })
        }
        try {
            val activity = window.get()
            val line = nodes(activity.window.decorView).saying("Reconnecting to STUDY-LAPTOP")!!
            assertTrue("the held device line still opens Devices", line.clickable)
            line.click()
            frames()
            val sheet = nodes(activity.window.decorView)
            assertNotNull(sheet.saying("Signed in as wren@example.org"))
            assertNotNull(sheet.saying("Reconnecting to STUDY-LAPTOP"))
            assertNotNull(sheet.saying("Play on"))
            assertEquals(emptyList<Long>(), link.chosen)
            sheet.starting("This phone")!!.click()
            assertEquals(listOf(HostUi.HERE), link.chosen)
        } finally {
            window.pause().stop().destroy()
            frames()
        }
    }

    /** C48, P64 Part B walk at 360 dp: the host's name stays whole when its sound words do not
     *  fit beside it, on the device line and on the mini player's line; the words give way. */
    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // (real text widths)
    fun theHostsNameKeepsItsRoomWhenItsWordsDoNotFit() {
        val stalled = F.there.copy(hostName = "Cedar", sound = "Playback stalled")
        var line: androidx.compose.ui.text.TextLayoutResult? = null
        var mini: androidx.compose.ui.text.TextLayoutResult? = null
        show {
            androidx.compose.foundation.layout.Column {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.width(120.dp)) {
                    PlayerDeviceLine(stalled, {}, nameLaidOut = { line = it })
                }
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.width(110.dp)) {
                    MiniHostLine(stalled, nameLaidOut = { mini = it })
                }
            }
        }
        for ((where, laid) in listOf("device line" to line, "mini player" to mini)) {
            assertNotNull("$where: the name was laid out", laid)
            assertEquals("$where: the whole name", "Cedar", laid!!.layoutInput.text.text)
            assertFalse("$where: the name is cut short", laid.isLineEllipsized(0) || laid.hasVisualOverflow)
        }
    }

    /** P64 read round, ruling 5: in the one-host mini player at 360 dp and font scale 1.3, with
     *  the devices button and Play both there, the host's sound words keep a readable width
     *  whatever its name (up to its 128 bytes), and the name is never squeezed to nothing. Each
     *  case is captured to `build/p64-captures`. */
    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // (real text widths)
    @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 1.3f)
    fun theMiniPlayersHostNameAndWordsBothHaveRoomAt360dpAndLargeText() {
        val names = listOf("WORKSTATION NORTH ROOM MEDIA PLAYBACK", "Cedar", "W".repeat(128))
        for ((index, name) in names.withIndex()) {
            val host = F.there.copy(hostName = name, sound = "Playback stalled")
            var laidName: androidx.compose.ui.text.TextLayoutResult? = null
            var laidWords: androidx.compose.ui.text.TextLayoutResult? = null
            val position = mutableStateOf(0L)
            val duration = mutableStateOf(200_000L)
            val activity = show {
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.width(360.dp)) {
                    MiniPlayerFace(
                        cover = "", title = "North Arcade", artist = "Fable", host = host, status = null,
                        statusIsError = false, liked = null, onLike = {}, playing = true, playEnabled = true,
                        onPlayPause = {}, onDevices = {}, position = position, duration = duration,
                        onOpen = {}, onNext = {}, onPrevious = {},
                        hostTextLaidOut = { isName, laid -> if (isName) laidName = laid else laidWords = laid },
                    )
                }
            }
            val words = checkNotNull(laidWords) { "$name: the words were not laid out" }
            assertTrue("$name: the words", words.layoutInput.text.text.endsWith("Playback stalled"))
            assertFalse("$name: the words are cut short", words.isLineEllipsized(0) || words.hasVisualOverflow)
            val laid = checkNotNull(laidName) { "$name: the name was not laid out" }
            val shown = laid.getLineEnd(0, visibleEnd = true)
            assertTrue("$name: the name is squeezed to $shown characters", shown >= minOf(name.length, 4))
            val view = activity.window.decorView
            val picture = android.graphics.Bitmap.createBitmap(view.width, view.height / 4, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(picture))
            val out = java.io.File("build/p64-captures").apply { mkdirs() }
            java.io.File(out, "mini-host-${index + 1}-360dp-1.3.png").outputStream().use {
                picture.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }

    /** P70 (C50) item 1: core's "Waiting for the device…" takes one line in the one-host mini
     *  player, where the host's words already are, and nothing moves when it comes or goes: not
     *  the bar's height, the title or the Play button. With no words before it (the cue beside
     *  the name, cut to the room left) and with words on a line of their own before it (the cue
     *  on that line). At 360 dp with font scale 1.3 here, and at the usual size below. */
    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // (real text widths)
    @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 1.3f)
    fun theWaitingCueTakesOneLineAndMovesNothingAt360dpAndLargeText() = theWaitingCueMovesNothing("360dp-1.3")

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun theWaitingCueTakesOneLineAndMovesNothingAtTheUsualSize() = theWaitingCueMovesNothing("360dp-1.0")

    private fun theWaitingCueMovesNothing(size: String) {
        val cue = "Waiting for the device\u2026"
        for ((case, before) in listOf("no-words" to "", "words" to "Playback stalled on the second line")) {
            val ordinary = F.there.copy(hostName = "WORKSTATION NORTH", sound = before)
            val host = mutableStateOf(ordinary)
            var laidWords: androidx.compose.ui.text.TextLayoutResult? = null
            var height = 0
            val position = mutableStateOf(0L)
            val duration = mutableStateOf(200_000L)
            val activity = show {
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.width(360.dp)
                    .then(androidx.compose.ui.Modifier.onGloballyPositioned { height = it.size.height })) {
                    MiniPlayerFace(
                        cover = "", title = "North Arcade", artist = "Fable", host = host.value, status = null,
                        statusIsError = false, liked = null, onLike = {}, playing = false, playEnabled = true,
                        onPlayPause = {}, onDevices = {}, position = position, duration = duration,
                        onOpen = {}, onNext = {}, onPrevious = {},
                        hostTextLaidOut = { isName, laid -> if (!isName) laidWords = laid },
                    )
                }
            }
            fun where(): Triple<Int, Any?, Any?> {
                val all = nodes(activity.window.decorView)
                val title = all.firstOrNull { node -> node.said.any { "North Arcade" in it } }?.boundsInWindow
                return Triple(height, title, all.saying("Play")?.boundsInWindow)
            }
            frames()
            val first = where()
            host.value = ordinary.copy(sound = cue, cue = true)
            frames()
            assertEquals("$size $case: the bar, the title and Play with the cue", first, where())
            val words = checkNotNull(laidWords) { "$size $case: the cue was not laid out" }
            assertTrue("$size $case: the cue", words.layoutInput.text.text.contains("Waiting"))
            assertEquals("$size $case: the cue takes one line", 1, words.lineCount)
            val view = activity.window.decorView
            val picture = android.graphics.Bitmap.createBitmap(view.width, view.height / 4, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(picture))
            val out = java.io.File("build/p70-captures").apply { mkdirs() }
            java.io.File(out, "mini-host-cue-$case-$size.png").outputStream().use {
                picture.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            host.value = ordinary
            frames()
            assertEquals("$size $case: the bar, the title and Play after the cue", first, where())
        }
    }

    @Test
    fun withNoOtherHostTheLineIsThePlainDevicesIcon() {
        val activity = show { PlayerDeviceLine(F.here, {}) }
        val all = nodes(activity.window.decorView)
        assertNotNull(all.saying("Devices"))
        assertNull(all.starting("Playing on"))
    }

    @Test
    fun theMiniPlayerNamesTheHostAndItsPlayIsHeldWithIt() {
        var taps = 0
        val host = mutableStateOf(F.there)
        val position = mutableStateOf(0L)
        val duration = mutableStateOf(1L)
        val activity = show {
            MiniPlayerFace(
                "", "What Lovers Do", "Maroon 5", host.value, null, false, null, {}, true, true, { taps++ }, {},
                position, duration, {}, {}, {},
            )
        }
        var all = nodes(activity.window.decorView)
        assertNotNull("line two names the host", all.firstOrNull { node -> node.said.contains("Playing on STUDY-LAPTOP") })
        assertTrue(all.saying("Pause")!!.clickable)
        assertTrue(all.saying("Devices")!!.clickable)
        host.value = F.held
        frames()
        all = nodes(activity.window.decorView)
        assertTrue("held: the button accepts a tap for feedback", all.saying("Pause")!!.clickable)
        all.saying("Pause")!!.click()
        assertEquals(1, taps)
        assertNotNull(all.firstOrNull { node -> node.said.contains("Reconnecting to STUDY-LAPTOP") })
    }

    @Test
    fun theHeldMiniPlayerNamesTheDeviceWhenNoSongIsKnown() {
        val position = mutableStateOf(0L)
        val duration = mutableStateOf(0L)
        val activity = show {
            MiniPlayerFace("", "", "", F.held.copy(playingOn = null), null, false, null,
                {}, false, true, {}, {}, position, duration, {}, {}, {})
        }
        val all = nodes(activity.window.decorView)
        assertNotNull(all.saying("STUDY-LAPTOP"))
        assertNotNull(all.saying("Reconnecting to STUDY-LAPTOP"))
        assertNull(all.saying("Nothing is playing"))
    }

    @Test
    fun theListHasItsThreeGroupsAndOnlyLiveRowsCanBeTapped() {
        val chosen = mutableListOf<Long>()
        val activity = show { HostDevicesList(F.nobody, onChoose = { chosen += it }) }
        val all = nodes(activity.window.decorView)
        for (heading in listOf("Nothing is playing", "Play on", "Not here just now")) {
            assertTrue(heading, all.saying(heading)!!.config.contains(SemanticsProperties.Heading))
        }
        assertNotNull(all.saying("Music you start plays on this phone."))
        val laptop = all.starting("STUDY-LAPTOP")!!
        assertEquals("under Play on, the name alone (P74 item 7)", "STUDY-LAPTOP", laptop.said.first())
        laptop.click()
        assertEquals(listOf(11L), chosen)
        val tablet = all.starting("Tablet")!!
        assertEquals("Tablet. Update Nexus Music on Tablet to control it from here", tablet.said.first())
        assertFalse("not here: cannot be tapped", tablet.clickable)
        assertFalse("with nobody the host, this phone has nothing to take", all.starting("This phone")!!.clickable)
    }

    /** PH1: with nobody the host, the music a restarted host left here is a row at the top with its
     *  paused song. It is not a host: no "Playing on" heading, no "playing now", no tick or accent.
     *  A tap on it starts it there, as its row under "Play on" did; "This phone" takes it, aimed at
     *  that device; and choosing the row is not yet having its music (the sheet stays open). */
    @Test
    fun musicLeftHereIsARowThatStartsThereAndThisPhoneTakesIt() {
        val chosen = mutableListOf<Long>()
        val activity = show { HostDevicesList(F.left, onChoose = { chosen += it }) }
        val all = nodes(activity.window.decorView)
        assertNull("nobody is the host", all.saying("Playing on"))
        assertNull(all.saying("Nothing is playing"))
        val laptop = all.starting("STUDY-LAPTOP")!!
        assertEquals("STUDY-LAPTOP. Paused \u00b7 What Lovers Do \u2014 Fable", laptop.said.first())
        assertTrue("Play on", all.saying("Play on")!!.config.contains(SemanticsProperties.Heading))
        laptop.click()
        all.starting("This phone")!!.click()
        assertEquals(listOf(11L, HostUi.HERE), chosen)
        assertFalse("choosing the left row is not yet having its music", F.left.hasMusic(11))
        assertEquals("This phone's take is aimed at the device whose music it is", JsonPrimitive(2), F.left.takeAim)
        assertEquals("with a host, at the host it shows", JsonPrimitive(3),
            F.there.copy(transportDevice = JsonPrimitive(3), takeFrom = JsonPrimitive(3)).takeAim)
    }

    @Test
    fun anOpenDevicesListNamesTheHeldHostEvenWithoutItsLiveRow() {
        val host = mutableStateOf(F.there)
        val activity = show { HostDevicesList(host.value, onChoose = {}) }
        assertNotNull(nodes(activity.window.decorView).starting("STUDY-LAPTOP"))
        host.value = F.held.copy(playingOn = null, nothingPlaying = F.nobody.nothingPlaying,
            playsHere = F.nobody.playsHere)
        frames()
        val all = nodes(activity.window.decorView)
        assertNotNull(all.saying("Reconnecting to STUDY-LAPTOP"))
        assertNull(all.saying("Nothing is playing"))
        assertNull(all.saying("Music you start plays on this phone."))
    }

    @Test
    @Config(application = App::class)
    fun theHeldSeekBarStillAcceptsAnAccessibilityPress() {
        val app = RuntimeEnvironment.getApplication()
        val ui = Ui(app.graph, Navigator.fresh())
        val view = checkNotNull(Steered.read(Json.parseToJsonElement(
            """{"handle":11,"position_ms":1000,"view":{"against":{"queue_number":1},"player":{"full":{"now":{"id":"lake","duration":230}}}}}""",
        ).jsonObject))
        val activity = show {
            androidx.compose.runtime.CompositionLocalProvider(LocalUi provides ui) { SeekBar(view, org.medianexus.music.playback.PlayerAim.Host(null, view.handle), held = true) }
        }
        val rail = checkNotNull(nodes(activity.window.decorView).saying("Seek"))
        val seek = rail.config.getOrNull(SemanticsActions.SetProgress)?.action
        assertNotNull("a held seek reaches the transport like a Play press does", seek)
        assertTrue(seek!!.invoke(0.5f))
        // The press writes the bar's own state (SeekLetGo, second closing round), which asks for a
        // frame, and the bar waits for the app's link to take the press on the link's own thread.
        // Ended with that frame asked for and not drawn, Robolectric's reset dropped it and no
        // later window in this class drew another frame (state no person can reach: the app's
        // main looper always runs). So the frame is drawn, then the bar is taken off the window,
        // which ends its wait, and that frame drawn too.
        frames()
        activity.setContent {}
        frames()
    }

    /** "Join a Jam" stands at the foot of the list, and only where there is one to be had. */
    @Test
    fun joinAJamIsTheLastRowAndOnlyWhereThereIsOne() {
        val chosen = mutableListOf<Long>()
        var opened = 0
        val jam = mutableStateOf<Pair<String, () -> Unit>?>(null)
        val activity = show { HostDevicesList(F.there, onChoose = { chosen += it }, joinAJam = jam.value) }
        assertNull(nodes(activity.window.decorView).saying("Join a Jam"))
        jam.value = "Join a Jam" to { opened++ }
        frames()
        val row = nodes(activity.window.decorView).last { it.clickable }
        assertTrue("Join a Jam" in row.said)
        row.click()
        assertEquals(1, opened)
        assertEquals("no device is chosen by it", emptyList<Long>(), chosen)
    }

    @Test
    fun aFollowerCanOnlyTakeTheMusicInStageA() {
        val chosen = mutableListOf<Long>()
        val activity = show { HostDevicesList(F.there, onChoose = { chosen += it }) }
        val all = nodes(activity.window.decorView)
        val host = all.starting("STUDY-LAPTOP")!!
        assertEquals("STUDY-LAPTOP, playing now. Playing What Lovers Do", host.said.first())
        assertFalse(host.clickable)
        assertFalse(all.starting("Living room PC")!!.clickable)
        all.starting("This phone")!!.click()
        assertEquals(listOf(HostUi.HERE), chosen)
    }

    @Test
    fun theListSaysWhichAccountItIsFor() {
        // The owner's two devices were on different accounts and nothing on screen said so.
        val activity = show { HostDevicesList(F.there, onChoose = {}, signedInAs = "Wren (wren@example.org)") }
        val all = nodes(activity.window.decorView)
        assertTrue(all.saying("Signed in as wren@example.org") != null)
        assertEquals("wren@example.org", accountShown("Wren (wren@example.org)"))
        assertEquals("Wren", accountShown("Wren ()"))
        assertEquals("Wren", accountShown("Wren"))
    }

    /** P74 item 7 (W74): following the PC, the sheet listed "This phone" under "Play on" with the
     *  phone's own last song from before it followed (the bridge's `this_about`, from the phone's
     *  own player, which keeps its queue while following). A row under "Play on" is the device's
     *  name alone, this phone or another; the row playing keeps its words, and so does a row's
     *  update line. */
    @Test
    fun aRowUnderPlayOnIsTheNameAloneWithNoSong() {
        val state = F.there.copy(
            thisPhone = HostUi.Row(HostUi.HERE, "This phone", phone = true, about = "Lose Something — Old Artist", tappable = true),
            playOn = listOf(F.pc, F.pixel.copy(update = "Update Nexus Music on Pocket Phone to control it from here")),
        )
        val activity = show { HostDevicesList(state, onChoose = {}) }
        val all = nodes(activity.window.decorView)
        val said = all.flatMap { it.said }
        assertEquals("This phone", all.starting("This phone")!!.said.first())
        assertFalse("no stale song of this phone's anywhere on the sheet: $said", said.any { "Lose Something" in it })
        assertEquals("Living room PC", all.starting("Living room PC")!!.said.first())
        assertFalse(said.any { "Let You Down" in it })
        assertEquals("Pocket Phone. Update Nexus Music on Pocket Phone to control it from here", all.starting("Pocket Phone")!!.said.first())
        assertFalse(said.any { "Homewrecker" in it })
        assertEquals("the row playing keeps its words", "STUDY-LAPTOP, playing now. Playing What Lovers Do", all.starting("STUDY-LAPTOP")!!.said.first())
    }

    @Test
    fun theHostRowIsThisPhoneWhileItIsTheHost() {
        val activity = show { HostDevicesList(F.here, onChoose = {}) }
        val all = nodes(activity.window.decorView)
        assertEquals("This phone, playing now. Playing Let You Down", all.starting("This phone")!!.said.first())
        assertTrue(all.starting("STUDY-LAPTOP")!!.clickable)
    }

    @Test
    fun aRowBeingMovedToSaysSoAndIsNotPressedTwice() {
        val activity = show { HostDevicesList(F.moving, onChoose = {}) }
        val row = nodes(activity.window.decorView).starting("Living room PC")!!
        assertEquals("Moving the music to Living room PC", row.config.getOrNull(SemanticsProperties.StateDescription))
        assertFalse(row.clickable)
    }

    @Test
    fun theOfferIsForItsOwnPress() {
        val taken = mutableListOf<String>()
        val activity = show { HostTroubleLine(F.notAnswering.trouble!!, { taken += it }) }
        val all = nodes(activity.window.decorView)
        assertNotNull(all.saying("STUDY-LAPTOP isn't answering."))
        all.saying("Play on this phone")!!.click()
        assertEquals(listOf("07".repeat(16)), taken)
    }

    @Test
    fun noOfferWhileTheCarHoldsTheMusic() {
        val activity = show { HostTroubleLine(F.carNotAnswering.trouble!!, {}) }
        val all = nodes(activity.window.decorView)
        assertNotNull(all.saying("Pocket Phone isn't answering."))
        assertNull(all.saying("Play on this phone"))
    }

    private class FakeLink(start: HostUi?) : HostLink {
        override val host = MutableStateFlow(start)
        val chosen = mutableListOf<Long>()
        var opened = 0
        override fun choose(row: Long, from: JsonPrimitive?) { chosen += row }
        override fun takeOffer(press: String) {}
        override fun devicesOpened() { opened++ }
    }

    @Test
    fun theListClosesOnceTheMusicHasMoved() {
        val link = FakeLink(F.here)
        var closed = 0
        val activity = show { HostDevicesPane(link) { closed++ } }
        frames(500)
        assertEquals(1, link.opened)
        nodes(activity.window.decorView).starting("Living room PC")!!.click()
        assertEquals(listOf(12L), link.chosen)
        link.host.value = F.there.copy(hostName = "Living room PC", line = "Playing on Living room PC", playingOn = F.pc)
        frames()
        assertEquals(1, closed)
    }

    /** The list goes first, or the Jam's page would open behind it. */
    @Test
    fun joinAJamClosesTheListAndThenOpens() {
        val order = mutableListOf<String>()
        val activity = show { HostDevicesPane(FakeLink(F.here), joinAJam = "Join a Jam" to { order += "opened" }) { order += "closed" } }
        frames(500)
        nodes(activity.window.decorView).last { "Join a Jam" in it.said && it.clickable }.click()
        frames()
        assertEquals(listOf("closed", "opened"), order)
    }

    /** The rule the list closes by, the moving state included. */
    @Test
    fun aChoiceIsDoneOnlyOnceTheRowHasTheMusicAndNothingMoves() {
        val pcHosts = F.there.copy(hostName = "Living room PC", playingOn = F.pc)
        assertFalse(F.moving.hasMusic(12))
        assertFalse(pcHosts.copy(moving = 12).hasMusic(12))
        assertTrue(pcHosts.hasMusic(12))
        assertFalse(F.here.hasMusic(12))
        assertFalse(F.there.hasMusic(HostUi.HERE))
        assertTrue(F.here.hasMusic(HostUi.HERE))
    }

    @Test
    fun theListStaysOpenWhenTheMusicCouldNotMove() {
        val link = FakeLink(F.here)
        var closed = 0
        val activity = show { HostDevicesPane(link) { closed++ } }
        frames(500)
        nodes(activity.window.decorView).starting("Living room PC")!!.click()
        // (What the row says of itself: the list was drawn in each state before "still open" counts, P100.)
        fun says() = nodes(activity.window.decorView).starting("Living room PC")!!.config.getOrNull(SemanticsProperties.StateDescription)
        val before = says()
        link.host.value = F.here.copy(moving = 12)
        frames()
        assertEquals("Moving the music to Living room PC", says())
        link.host.value = F.here
        frames()
        assertEquals(before, says())
        assertEquals(0, closed)
    }

    @Test
    fun theListGoesWhenTheLinkHasNothingToShow() {
        val link = FakeLink(F.here)
        var closed = 0
        val activity = show { HostDevicesPane(link) { closed++ } }
        frames(500)
        link.host.value = null
        frames()
        assertEquals(1, closed)
    }
}
