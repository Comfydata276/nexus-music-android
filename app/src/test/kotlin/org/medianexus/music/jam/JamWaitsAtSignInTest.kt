package org.medianexus.music.jam

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.R
import org.medianexus.music.graph
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.signin.SignInScreen
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The app opened by a Jam's link with nobody signed in: the sign-in form says that the Jam waits, and
 * where one joins without signing in. (The link is put where [org.medianexus.music.Graph.jamOffered]
 * puts it, which does so only in a build with joining a Jam in it.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, qualifiers = "w360dp-h640dp-mdpi")
class JamWaitsAtSignInTest {
    @get:Rule val composeAwake = ComposeAwake()

    private val app = RuntimeEnvironment.getApplication()
    private val code = "0123456789abcdef".repeat(3)
    private val link = "https://jam.example.org/jam/$code"
    private val opens = "Sign in and the Jam opens here."
    private val orBack = "To join without signing in, press Back and join in your browser."
    private var screen: ActivityController<ComponentActivity>? = null

    @After
    fun stop() {
        screen?.let { runCatching { it.pause().stop().destroy() } }
        frames()
    }

    private fun frames(millis: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    private fun draw(onBack: (() -> Unit)? = null) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        screen = controller
        controller.get().setContent { NexusTheme(THEMES[0]) { SignInScreen(app.graph, onBack) } }
        frames()
        assertTrue("the form", app.getString(R.string.sign_in_title) in labels())
    }

    private fun nodes(): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        fun roots(view: View): List<ViewRootForTest> = when (view) {
            is ViewRootForTest -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
            else -> emptyList()
        }
        return roots(screen!!.get().window.decorView).onEach { it.measureAndLayoutForTest() }.flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
    }

    private val SemanticsNode.says get() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun labels() = nodes().flatMap { it.says }

    /** What the form says of a Jam. */
    private fun ofAJam() = labels().filter { "Jam" in it }

    @Test
    fun aLinkThatWaitsIsSaidAndSoIsTheWayWithoutSigningIn() {
        app.graph.jams.offer(link)
        draw()
        assertEquals(listOf("$opens $orBack"), ofAJam())
        assertTrue("nothing of the link itself", labels().none { code in it || "jam.example.org" in it })
    }

    @Test
    fun aLinkThatComesWhileTheFormIsOpenIsSaidToo() {
        draw()
        assertEquals("no Jam waits", emptyList<String>(), ofAJam())
        app.graph.jams.offer(link)
        frames()
        assertEquals(listOf("$opens $orBack"), ofAJam())
    }

    /** Back from the form for a one-time code is to the form for a password. */
    @Test
    fun onTheFormForACodeBackIsNotSaidToLeadToTheBrowser() {
        app.graph.jams.offer(link)
        draw()
        nodes().single { app.getString(R.string.use_code) in it.says && it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        frames()
        assertTrue(app.getString(R.string.code_title) in labels())
        assertEquals(listOf(opens), ofAJam())
    }

    /** Signing in again while the music plays: Back is to the app. */
    @Test
    fun signingInAgainBackIsNotSaidToLeadToTheBrowser() {
        app.graph.jams.offer(link)
        draw(onBack = {})
        assertEquals(listOf(opens), ofAJam())
    }

    @Test
    fun sharedTextWithNoJamsLinkInItOpensNoJam() {
        app.graph.jams.offer("nothing here")
        draw()
        assertEquals(emptyList<String>(), ofAJam())
    }
}
