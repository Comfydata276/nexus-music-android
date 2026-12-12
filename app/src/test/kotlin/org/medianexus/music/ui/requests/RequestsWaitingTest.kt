package org.medianexus.music.ui.requests

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.AppSession
import org.medianexus.music.requests.RequestsWords
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * Review of P39, M2: Requests, an outside artist and an outside album, restored (the navigator is
 * kept through the process being stopped) with the server out and no decision yet. Each says
 * what core's re-check says: "checking" exactly while `app_session.checking` is true, "can't be
 * reached" once it is false; verified, as before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, qualifiers = "w360dp-h640dp-mdpi")
class RequestsWaitingTest {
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

    private val scope = AppScope(buildJsonObject { put("generation", 1) })
    private fun session(verified: Boolean, checking: Boolean, offline: Boolean = false) = AppSession(scope, offline, verified, checking = checking)
    private val checkingWords get() = RequestsWords["checking"]
    private val unavailable get() = RequestsWords["unavailable"]

    @Test
    fun theWordsFollowCoresCheckingWhileUnverified() {
        assertEquals(checkingWords, requestsWaitingWords(false, false, session(verified = false, checking = true)))
        assertEquals(unavailable, requestsWaitingWords(false, false, session(verified = false, checking = false)))
        // (A decision once observed does not keep it "can't be reached" while core is checking.)
        assertEquals(checkingWords, requestsWaitingWords(false, true, session(verified = false, checking = true)))
        // Verified, or no session: as before.
        assertEquals(checkingWords, requestsWaitingWords(false, false, session(verified = true, checking = false)))
        assertEquals(unavailable, requestsWaitingWords(false, true, session(verified = true, checking = false)))
        assertEquals(checkingWords, requestsWaitingWords(false, false, null))
        // Switched off says so whatever the session.
        assertEquals(RequestsWords["disabled"], requestsWaitingWords(true, false, session(verified = false, checking = true)))
        // Offline: not core's re-check (no check runs), as before.
        assertEquals(checkingWords, requestsWaitingWords(false, false, session(verified = false, checking = false, offline = true)))
    }

    private fun roots(view: View): List<ViewRootForTest> = when {
        view is ViewRootForTest -> listOf(view)
        view is ViewGroup -> (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)

    private fun texts(content: @Composable () -> Unit): List<String> {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { made += it }.get()
        activity.setContent { NexusTheme(THEMES[0]) { content() } }
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
        return roots(activity.window.decorView).flatMap { all(it.semanticsOwner.rootSemanticsNode) }
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
    }

    @Test
    fun eachOfTheThreePagesRestoredSaysCheckingThenCantReach() {
        // Requests, an outside artist (its name), an outside album (its title): each page's
        // restored state is this view, with the page's own title (`RequestsPage`,
        // `OutsideArtistPage`, `OutsideAlbumPage` call `RequestsNotHere`).
        for (title in listOf("Requests", "Paper Lanterns", "First Light")) {
            for ((checking, words) in listOf(true to checkingWords, false to unavailable)) {
                val said = requestsWaitingWords(false, false, session(verified = false, checking = checking))
                // (No "Try again" here: it is the shell's, which the test does not make.)
                val shown = texts { RequestsNotHereView(title, said, {}, null) }
                assertTrue("$title, checking $checking: $shown", title in shown && words in shown)
            }
        }
        // The three pages draw it when there is no decision (not a blank page).
        val source = java.io.File("src/main/kotlin/org/medianexus/music/ui/requests")
        assertTrue(source.resolve("RequestsPage.kt").readText().contains("RequestsNotHere(stringResource(R.string.requests))"))
        val outside = source.resolve("OutsidePages.kt").readText()
        assertTrue(outside.contains("requestsHere() ?: run { RequestsNotHere(route.name); return }"))
        assertTrue(outside.contains("requestsHere() ?: run { RequestsNotHere(route.title); return }"))
    }
}
