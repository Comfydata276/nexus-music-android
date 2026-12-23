package org.medianexus.music.ui.settings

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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.BuildConfig
import org.medianexus.music.DatabasesClosed
import org.medianexus.music.R
import org.medianexus.music.graph
import org.medianexus.music.nexus.BackendStandIn
import org.medianexus.music.nexus.Nexus
import org.medianexus.music.nexus.RecapStatus
import org.medianexus.music.nexus.JournalScope
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Navigator
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * S1P: the order of Settings' rows on the phone as the owner approved it (18 Dec 2026), read off
 * the real Settings page of a phone signed in through the Nexus server's machine, as a person
 * meets them from the top of each section: the rows' titles and the section's headings, in
 * order. Each row that shows only some of the time is read shown and hidden.
 *
 * Sound: Streaming quality; On mobile data; Download quality; then "Volume and tone".
 * Storage: Offline mode; "Downloads": Download on Wi-Fi only; Downloaded songs; "Kept songs";
 * "Cache". Account (the lead's ruling of 18 Dec, 23:53: only Device name moves until the owner
 * answers): Signed in as (Sign out); Device name; (Let other devices change volume); Listening
 * history; "Your devices"; "Change password". About: the version; Updates; Update channel; (What
 * this server records); Send diagnostics to your Nexus server; Diagnostics; Licences.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, qualifiers = "w360dp-h640dp-mdpi")
class SettingsOrderTest {
    @get:Rule val databasesClosed = DatabasesClosed()
    @get:Rule val composeAwake = ComposeAwake()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val made = mutableListOf<ActivityController<ComponentActivity>>()

    @Before
    fun start() {
        standIn.start()
        standIn.answer = { standIn.there(it) }
        runBlocking { app.graph.session.restored() }
        standIn.signIn(app)
    }

    @After
    fun stop() {
        for (c in made) runCatching { if (!c.get().isDestroyed) c.pause().stop().destroy() }
        made.clear()
        frames(100)
        try {
            val graph = app.graph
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
        } finally {
            standIn.stop()
        }
    }

    // ---- what is on the page -------------------------------------------------------------------

    private fun frames(millis: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)
    private fun roots(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
        else -> emptyList()
    }
    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun texts(view: View): List<String> {
        roots(view).forEach { it.measureAndLayoutForTest() }
        return roots(view).flatMap { nodes(it.semanticsOwner.unmergedRootSemanticsNode) }
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
    }
    private fun press(view: View, words: String) = roots(view).flatMap { nodes(it.semanticsOwner.rootSemanticsNode) }
        .first { node -> node.config.getOrNull(SemanticsActions.OnClick) != null && node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == words } == true }
        .config[SemanticsActions.OnClick].action!!.invoke()

    private fun s(id: Int) = app.getString(id)

    private fun settings(): View {
        val graph = app.graph
        val ui = Ui(graph, Navigator.fresh())
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) { CompositionLocalProvider(LocalUi provides ui) { SettingsPage(graph, onBack = {}) } }
        }
        frames()
        return controller.get().window.decorView
    }

    /** The section's row titles and headings in the order they are met, of those [known]. */
    private fun section(page: View, chip: Int, known: Collection<String>): List<String> {
        press(page, s(chip))
        frames()
        return texts(page).filter { it in known }
    }

    // ---- sometimes-shown rows, put in each state --------------------------------------------------

    /** Core's word that the account's live line is there ("Let other devices change volume" needs it). */
    private fun liveSupported(nexus: Nexus, on: Boolean) {
        @Suppress("UNCHECKED_CAST")
        val flow = Nexus::class.java.getDeclaredField("liveCapability").apply { isAccessible = true }.get(nexus) as MutableStateFlow<Boolean>
        flow.value = on
    }

    /** Whatever the app hears for itself (a check of the account, its line) says anew whether the
     *  live line is there, on its one worker: nothing is said there while [during] runs. */
    private fun appsAnswerHeld(nexus: Nexus, during: () -> Unit) {
        val held = CountDownLatch(1)
        val done = CountDownLatch(1)
        nexus.workers.first().execute { held.countDown(); done.await(20, TimeUnit.SECONDS) }
        assertTrue("the app's worker is held", held.await(10, TimeUnit.SECONDS))
        try { during() } finally { done.countDown() }
    }

    /** Core's recap status for the signed-in account ("What this server records" shows with one). */
    private fun recap(nexus: Nexus, shown: Boolean) {
        @Suppress("UNCHECKED_CAST")
        val flow = Nexus::class.java.getDeclaredField("keptRecapStatus").apply { isAccessible = true }.get(nexus) as MutableStateFlow<RecapStatus?>
        flow.value = if (!shown) null else RecapStatus(
            scope = JournalScope(kotlinx.serialization.json.JsonPrimitive(BackendStandIn.BACKEND_ID), kotlinx.serialization.json.JsonPrimitive(1), kotlinx.serialization.json.JsonPrimitive(1)),
            confirmed = true, notice = null, accepting = false, accountFull = false,
            row = "accepted", rowWords = "Recording for your recap.", readable = false,
        )
    }

    // ---- the pages ---------------------------------------------------------------------------------

    @Test
    fun soundHasDownloadQualityAfterTheStreamingChoices() {
        val graph = app.graph
        val known = listOf(R.string.streaming_quality, R.string.on_mobile_data, R.string.download_quality, R.string.volume_and_tone,
            R.string.even_out_volume, R.string.level, R.string.level_by, R.string.untagged, R.string.mono_audio, R.string.equaliser,
            R.string.preamp, R.string.downloads).map(::s)
        graph.settings.update { it.copy(normalize = false, equalizer = false) }
        val page = settings()
        assertEquals(
            listOf(R.string.streaming_quality, R.string.on_mobile_data, R.string.download_quality, R.string.volume_and_tone,
                R.string.even_out_volume, R.string.mono_audio, R.string.equaliser).map(::s),
            section(page, R.string.sound, known),
        )
        graph.settings.update { it.copy(normalize = true, equalizer = true) }
        frames()
        assertEquals(
            listOf(R.string.streaming_quality, R.string.on_mobile_data, R.string.download_quality, R.string.volume_and_tone,
                R.string.even_out_volume, R.string.level, R.string.level_by, R.string.untagged, R.string.mono_audio,
                R.string.equaliser, R.string.preamp).map(::s),
            section(page, R.string.sound, known),
        )
    }

    @Test
    fun storageDownloadsKeepWifiOnlyThenDownloadedSongs() {
        val graph = app.graph
        val known = listOf(R.string.offline_mode, R.string.downloads, R.string.download_quality, R.string.wifi_only,
            R.string.downloaded_songs, R.string.kept_songs, R.string.keep_songs, R.string.fetch_ahead, R.string.cache,
            R.string.cover_art_and_pages).map(::s)
        graph.settings.update { it.copy(cacheLimitMb = 0) }
        val page = settings()
        assertEquals(
            listOf(R.string.offline_mode, R.string.downloads, R.string.wifi_only, R.string.downloaded_songs,
                R.string.kept_songs, R.string.keep_songs, R.string.cache, R.string.cover_art_and_pages).map(::s),
            section(page, R.string.storage, known),
        )
        graph.settings.update { it.copy(cacheLimitMb = org.medianexus.music.store.CACHE_LIMITS.last { l -> l > 0 }) }
        frames()
        assertEquals(
            listOf(R.string.offline_mode, R.string.downloads, R.string.wifi_only, R.string.downloaded_songs,
                R.string.kept_songs, R.string.keep_songs, R.string.fetch_ahead, R.string.cache, R.string.cover_art_and_pages).map(::s),
            section(page, R.string.storage, known),
        )
    }

    @Test
    fun accountHasDeviceNameUnderWhoIsSignedIn() {
        val graph = app.graph
        val nexus = graph.nexus!!
        val who = checkNotNull(nexus.shown.value?.who) { "who is signed in" }
        val known = listOf(who) + listOf(R.string.device_name, R.string.your_devices, R.string.change_password,
            R.string.nexus_history_title, R.string.link_volume_permission).map(::s)
        val page = settings()
        // "Your devices" is the heading and, before they are asked for, the row that shows them;
        // "Change password" the heading and the row that opens it.
        fun order(volume: Boolean) = listOf(who, s(R.string.device_name)) +
            (if (volume) listOf(s(R.string.link_volume_permission)) else emptyList()) +
            listOf(R.string.nexus_history_title, R.string.your_devices, R.string.your_devices,
                R.string.change_password, R.string.change_password).map(::s)
        liveSupported(nexus, false)
        assertEquals(order(volume = false), section(page, R.string.account, known))
        if (graph.phoneLink != null) {
            appsAnswerHeld(nexus) {
                liveSupported(nexus, true)
                frames()
                assertEquals(order(volume = true), section(page, R.string.account, known))
            }
        } else {
            // (A build without the live line never shows it: nothing more to read.)
            assertEquals(false, BuildConfig.NEXUS_LIVE)
        }
    }

    @Test
    fun aboutSaysWhatTheServerRecordsBeforeSendingDiagnostics() {
        val graph = app.graph
        val nexus = graph.nexus!!
        val version = app.getString(R.string.app_version, BuildConfig.VERSION_NAME)
        val known = listOf(version) +
            listOf(R.string.updates, R.string.update_channel, R.string.nexus_records_title, R.string.diagnostics_send,
                R.string.diagnostics, R.string.licences).map(::s)
        val page = settings()
        // (The JVM tests make no updater, so Updates and Update channel are not here: they are
        // not moved, and the walk on the real build reads them in their place.)
        val updates = if (graph.updates != null) listOf(R.string.updates, R.string.update_channel).map(::s) else emptyList()
        recap(nexus, shown = false)
        frames()
        assertEquals(
            listOf(version) + updates +
                listOf(R.string.diagnostics_send, R.string.diagnostics, R.string.licences).map(::s),
            section(page, R.string.about, known),
        )
        recap(nexus, shown = true)
        frames()
        assertEquals(
            listOf(version) + updates +
                listOf(R.string.nexus_records_title, R.string.diagnostics_send, R.string.diagnostics, R.string.licences).map(::s),
            section(page, R.string.about, known),
        )
    }
}
