package org.medianexus.music.ui.settings

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.nexus.JournalScope
import org.medianexus.music.nexus.RecapStatus
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.held.HeldPlace
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog

/**
 * RECAP-A1: the yearly recap notice opens by itself once, as Windows opens it (signin.rs
 * `RECAP_OFFERED`): per account and sign-in life, this run, while core offers it and the device
 * records; after the sign-in's own screens and notice and after the held-history question; only in
 * front, over the plain window. Later shuts it for the run; Accept is told to core; another account
 * or life gets its own once; an accepted account sees nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
class RecapByItselfTest {
    @get:Rule val composeAwake = ComposeAwake()
    private val scope = JournalScope(JsonPrimitive("b0"), JsonPrimitive("7"), JsonPrimitive(1))
    private val other = JournalScope(JsonPrimitive("b0"), JsonPrimitive("8"), JsonPrimitive(1))
    private val notice = "What is recorded\n\nYour plays, likes and playlists.\n\nYou can say Later."
    private fun offered(on: JournalScope = scope, words: String = "Row: offered") =
        RecapStatus(on, confirmed = false, notice = notice, accepting = false, accountFull = false,
            row = "offered", rowWords = words, readable = true)
    private fun accepted(on: JournalScope = scope) =
        RecapStatus(on, confirmed = true, notice = null, accepting = false, accountFull = false,
            row = "accepted", rowWords = "Yearly recap recording accepted.", readable = true, acceptedText = "Accepted, in core's words.")

    private class Told : RecapNoticeTold {
        val said = mutableListOf<String>()
        override fun refresh(scope: JournalScope) { said += "refresh" }
        override fun accept(scope: JournalScope) { said += "accept" }
        override fun later() { said += "later" }
        override fun hidden() { said += "hidden" }
        override fun shown() { said += "shown" }
    }

    private val told = Told()
    private var offer = RecapOffer()
    private val place = HeldPlace()
    private val status = mutableStateOf<RecapStatus?>(null)
    private val first = mutableStateOf(true)
    private val heldQuiet = mutableStateOf(true)
    private val carConnected = mutableStateOf<Boolean?>(null)
    private val carSettled = mutableStateOf(true)
    private val made = mutableListOf<ActivityController<out ComponentActivity>>()

    private class RecreatingActivity : ComponentActivity() {
        var recreating = false
        override fun isChangingConfigurations(): Boolean = recreating
    }

    @Before
    fun pauseChoreographer() = ShadowChoreographer.setPaused(true)

    @After
    fun end() {
        try {
            for (controller in made) runCatching { if (!controller.get().isDestroyed) controller.pause().stop().destroy() }
            frames()
        } finally {
            ShadowChoreographer.setPaused(false)
        }
    }

    private fun frames(millis: Long = 200) {
        val looper = shadowOf(Looper.getMainLooper())
        val end = SystemClock.uptimeMillis() + millis
        val step = ((ShadowChoreographer.getFrameDelay().toNanos() + 999_999L) / 1_000_000L).coerceAtLeast(1L)
        looper.idle()
        while (true) {
            val now = SystemClock.uptimeMillis()
            if (now >= end) break
            looper.idleFor(minOf(step, end - now), TimeUnit.MILLISECONDS)
        }
    }

    private fun composeRoots(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { composeRoots(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun nodes(view: View) = composeRoots(view).flatMap { nodes(it.semanticsOwner.rootSemanticsNode) }
    private fun words(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    private fun dialog(): ComponentDialog? = (ShadowDialog.getLatestDialog() as? ComponentDialog)?.takeIf { it.isShowing }
    private fun up() = dialog()!!.window!!.decorView
    private fun texts() = nodes(up()).flatMap(::words)
    private fun press(name: String) {
        nodes(up()).first { it.config.getOrNull(SemanticsActions.OnClick) != null && name in words(it) }
            .config[SemanticsActions.OnClick].action!!.invoke()
        frames()
    }

    /** The window's focus as Android gives it (see RecapNoticeTest). */
    private fun focus(decor: View, has: Boolean) {
        val root = View::class.java.getMethod("getViewRootImpl").invoke(decor)!!
        val one = root.javaClass.methods.firstOrNull { it.name == "windowFocusChanged" && it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType)) }
        if (one != null) one.invoke(root, has)
        else root.javaClass.getMethod("windowFocusChanged", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).invoke(root, has, true)
        frames(50)
    }

    private fun app(window: Boolean = true, read: Boolean = false): ActivityController<ComponentActivity> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                // (With Settings' row beside it, as About shows it, Read wired as the app wires it.)
                if (read) RecordingSetting(status.value, told, seen = offer::seen)
                RecapNoticeByItself(status.value, offer, first.value, heldQuiet.value, place, told, carConnected.value, carSettled.value)
            }
        }
        frames()
        focus(controller.get().window.decorView, window)
        return controller
    }

    /** It came up by itself, over the plain window, in front. */
    private fun cameUp(): ActivityController<ComponentActivity> {
        val controller = app()
        status.value = offered()
        frames(2_000)
        assertNotNull("the notice opened by itself", dialog())
        focus(up(), true)
        return controller
    }

    @Test
    fun itOpensByItselfOnceWithTheNoticeAndLaterShutsItForTheRun() {
        cameUp()
        assertTrue("the notice, as Read opens it", "Your plays, likes and playlists." in texts())
        assertTrue("with Later and Accept", "Later" in texts() && "Accept" in texts())
        told.said.clear()
        press("Later")
        assertNull("Later closes it", dialog())
        assertEquals(listOf("later", "hidden"), told.said)
        status.value = offered(words = "Row: offered, asked again")
        frames(5_000)
        assertNull("not again this run, whatever core says anew", dialog())
    }

    @Test
    fun itWaitsForTheSignInAndTheHeldQuestionAndTheFront() {
        first.value = false
        val controller = app()
        status.value = offered()
        frames(5_000)
        assertNull("the sign-in form, its bar, its notice, or not recording: nothing", dialog())
        first.value = true
        heldQuiet.value = false
        frames(5_000)
        assertNull("the held-history question asks first", dialog())
        heldQuiet.value = true
        controller.pause()
        frames(5_000)
        assertNull("not while the app is not in front (the car, a media button)", dialog())
        controller.resume()
        focus(controller.get().window.decorView, false)
        frames(5_000)
        assertNull("not under another window", dialog())
        focus(controller.get().window.decorView, true)
        frames(2_000)
        assertNotNull("then once", dialog())
    }

    @Test
    fun anAcceptedAccountSeesNothing() {
        app()
        status.value = accepted()
        frames(5_000)
        assertNull(dialog())
    }

    @Test
    fun acceptFromTheOpenedNoticeIsToldAndItEndsAsReadWouldShowIt() {
        cameUp()
        press("Accept")
        assertEquals("accept", told.said.last())
        status.value = accepted()
        frames()
        assertTrue("the accepted text, with Done", "Accepted, in core's words." in texts() && "Done" in texts())
        press("Done")
        assertNull(dialog())
        frames(5_000)
        assertNull("not again", dialog())
    }

    @Test
    fun anotherAccountAndAnotherLifeEachGetTheirOwnOnce() {
        cameUp()
        press("Later")
        status.value = offered(other)
        frames(2_000)
        assertNotNull("another account's own once", dialog())
        focus(up(), true)
        press("Later")
        status.value = offered(scope.copy(life = JsonPrimitive(2)))
        frames(2_000)
        assertNotNull("the first account signed in again: a new life", dialog())
    }

    /** The screen made anew under it (the process lives on): still open, the same once, not a second. */
    @Test
    fun theScreenMadeAnewKeepsItOpenAndDoesNotOpenItAgain() {
        val before = cameUp()
        before.pause().stop().destroy()
        frames()
        app()
        frames()
        assertNotNull("still open", dialog())
        focus(up(), true)
        press("Later")
        frames(5_000)
        assertNull("and shut for the run", dialog())
    }

    /** RECAP-A1b (R-A1 should-know 5): hidden while open (the sign-in bar, a sign-in notice, recording
     *  switched off), it comes back only through the first opening's wait, never at once under a
     *  finger that has just pressed something else. */
    @Test
    fun hiddenWhileOpenItComesBackOnlyThroughTheWait() {
        val controller = cameUp()
        first.value = false
        frames()
        assertNull("hidden under the sign-in's own screens", dialog())
        // (Something of the sign-in's still in front of ours as it ends.)
        focus(controller.get().window.decorView, false)
        first.value = true
        frames(3_000)
        assertNull("not back at once: only through the wait, over the plain window", dialog())
        focus(controller.get().window.decorView, true)
        frames(2_000)
        assertNotNull("then back, the same once", dialog())
        focus(up(), true)
        press("Later")
        frames(5_000)
        assertNull("Later: shut for the run", dialog())
    }

    /** RECAP-A1b (R-A1 should-know 6): Read pressed in the moment before it opens by itself, and
     *  Later there: that notice, had open and closed, is this run's once. */
    @Test
    fun aNoticeHadFromReadAndClosedIsTheOnce() {
        val controller = app(read = true)
        val decor = controller.get().window.decorView
        status.value = offered()
        frames(100)
        nodes(decor).first { it.config.getOrNull(SemanticsActions.OnClick) != null && "Read" in words(it) }
            .config[SemanticsActions.OnClick].action!!.invoke()
        focus(decor, false)
        assertNotNull("Read opened it", dialog())
        focus(up(), true)
        told.said.clear()
        press("Later")
        assertNull("Later closes it", dialog())
        assertEquals(listOf("later", "hidden"), told.said)
        focus(decor, true)
        frames(5_000)
        assertNull("not again by itself this run", dialog())
    }

    /** RECAP-A1c (pure decision): connected blocks; not connected allows; unknown waits while
     *  unsettled within the bound, then allows once settled or after the bound. */
    @Test
    fun carStateDecisionBlocksConnectedAndAllowsNotConnectedOrUnknown() {
        assertEquals(RecapCarGate.BLOCK, recapCarGate(carConnected = true, carSettled = true, unknownElapsedMs = 0L))
        assertEquals(RecapCarGate.BLOCK, recapCarGate(carConnected = true, carSettled = false, unknownElapsedMs = CAR_SETTLE_WAIT_MS))
        assertEquals(RecapCarGate.ALLOW, recapCarGate(carConnected = false, carSettled = true, unknownElapsedMs = 0L))
        assertEquals(RecapCarGate.ALLOW, recapCarGate(carConnected = null, carSettled = true, unknownElapsedMs = 0L))
        assertEquals(RecapCarGate.WAIT_SETTLE, recapCarGate(carConnected = null, carSettled = false, unknownElapsedMs = CAR_SETTLE_WAIT_MS - 1L))
        assertEquals(RecapCarGate.ALLOW, recapCarGate(carConnected = null, carSettled = false, unknownElapsedMs = CAR_SETTLE_WAIT_MS))
    }

    /** RECAP-A1c: while a car is connected the notice does not open by itself and the once is not
     *  spent; when the car disconnects it opens through the same plain-window wait. Read in Settings
     *  still opens it while the car is connected. */
    @Test
    fun carConnectedBlocksAutoOpenWithoutSpendingOnceThenOpensWhenCarLeaves() {
        carConnected.value = true
        val controller = app(read = true)
        val decor = controller.get().window.decorView
        status.value = offered()
        frames(5_000)
        assertNull("not while the car is connected", dialog())

        // Car disconnects while another window holds focus: must still wait for a plain window.
        focus(decor, false)
        carConnected.value = false
        frames(3_000)
        assertNull("after car leaves, still waits for a plain window", dialog())
        focus(decor, true)
        frames(2_000)
        assertNotNull("opens once after car leaves and plain-window wait passes", dialog())
        focus(up(), true)
        press("Later")
        frames(5_000)
        assertNull("Later shuts it for the run", dialog())

        // Read in Settings still opens the notice even while the car is connected.
        carConnected.value = true
        frames()
        nodes(decor).first { it.config.getOrNull(SemanticsActions.OnClick) != null && "Read" in words(it) }
            .config[SemanticsActions.OnClick].action!!.invoke()
        frames()
        assertNotNull("Read in Settings still opens the notice while car is connected", dialog())
    }

    /** RECAP-A1c: unknown car state (Android Auto absent or unreadable) behaves as today. */
    @Test
    fun carUnknownBehavesAsToday() {
        carConnected.value = null
        app()
        status.value = offered()
        frames(2_000)
        assertNotNull("unknown car state opens once as today", dialog())
    }

    /** RECAP-A1c (R-A1 should-know 4): activity recreation (font scale, locale) while an Accept is
     *  in flight must not tell core Later or Hidden (which would drop an unwritten Accept); the
     *  recreated screen keeps the dialog open waiting on the same Accept and finishes on Done. */
    @Test
    fun recreationWhileAcceptIsOutDoesNotDropAccept() {
        val before = Robolectric.buildActivity(RecreatingActivity::class.java).setup()
        made += before
        before.get().setContent {
            NexusTheme(THEMES[0]) {
                RecapNoticeByItself(status.value, offer, first.value, heldQuiet.value, place, told, carConnected.value)
            }
        }
        frames()
        focus(before.get().window.decorView, true)
        status.value = offered()
        frames(2_000)
        assertNotNull("opened by itself", dialog())
        focus(up(), true)

        press("Accept")
        status.value = offered().copy(accepting = true, words = "Accepting…")
        frames()
        told.said.clear()

        // Activity recreates for a configuration change while Accept is still waiting on the server.
        before.get().recreating = true
        before.pause().stop().destroy()
        frames()
        assertEquals("recreation must not send later or hidden to core", emptyList<String>(), told.said)

        // Recreated activity mounts with the same dialog still waiting on the server's answer.
        app()
        frames()
        assertNotNull("dialog stays open after recreation", dialog())
        assertTrue("still showing core's accepting words", "Accepting…" in texts())
        focus(up(), true)

        // Server answers accepted: dialog turns to Done without pressing Accept a second time.
        status.value = accepted()
        frames()
        assertTrue("finishes on Done with accepted text", "Accepted, in core's words." in texts() && "Done" in texts())
        press("Done")
        assertNull(dialog())
    }

    /** RECAP-A1c guard: only isChangingConfigurations skips hidden/later; real backgrounding and
     *  sign-in/recording hiding still tell core hidden/later as before. */
    @Test
    fun realBackgroundAndHideStillTellCoreHiddenAndLater() {
        val controller = cameUp()
        press("Accept")
        status.value = offered().copy(accepting = true, words = "Accepting…")
        frames()
        told.said.clear()

        // Going to the background (not a configuration change) must still tell core hidden.
        controller.pause()
        frames()
        assertEquals(listOf("hidden"), told.said)
        controller.resume()
        frames()
        told.said.clear()

        // Hidden by sign-in's own screens (`first = false`) must still tell core later and hidden.
        first.value = false
        frames()
        assertEquals(listOf("later", "hidden"), told.said)
    }

    /** RECAP-A1c: at cold start while the first car read has not yet settled (`carConnected = null`,
     *  `carSettled = false`), the self-opening wait does not start. When the read answers connected,
     *  the notice stays closed without spending the once and opens once the car leaves. */
    @Test
    fun coldStartWaitsForCarStateToSettleBeforeOpening() {
        carConnected.value = null
        carSettled.value = false
        app()
        status.value = offered()
        frames(1_500)
        assertNull("must not open before initial car read settles", dialog())

        // Initial read answers connected: stays closed and does not spend the once.
        carConnected.value = true
        carSettled.value = true
        frames(3_000)
        assertNull("still closed once initial read answers connected", dialog())

        // Car leaves: now opens through the normal wait.
        carConnected.value = false
        frames(2_000)
        assertNotNull("opens after car leaves", dialog())
    }

    /** RECAP-A1c: if the car provider hangs past CAR_SETTLE_WAIT_MS at cold start, the notice falls
     *  back to unknown and opens through the normal plain-window wait. */
    @Test
    fun coldStartFallsBackToUnknownAfterSettleBound() {
        carConnected.value = null
        carSettled.value = false
        app()
        status.value = offered()
        frames(1_500)
        assertNull("does not open before CAR_SETTLE_WAIT_MS bound", dialog())
        frames(CAR_SETTLE_WAIT_MS + 1_500)
        assertNotNull("falls back to unknown and opens after CAR_SETTLE_WAIT_MS bound", dialog())
    }
}
