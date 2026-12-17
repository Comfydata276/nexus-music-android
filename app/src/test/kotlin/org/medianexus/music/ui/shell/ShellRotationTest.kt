package org.medianexus.music.ui.shell

import android.content.res.Configuration
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.core.Core
import org.medianexus.music.core.CoreHttp
import org.medianexus.music.graph
import org.medianexus.music.nexus.BackendStandIn
import org.medianexus.music.ui.ComposeAwake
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
 * Rotation across the portrait <-> short-landscape layout switch through the real [Shell]
 * composable inside a [ComponentActivity]: Search words, results, marks, filter chip, kept search,
 * open page stack, open Batch box, in-flight "Asking…" requests, and open confirmation sheets must
 * survive both directions without resetting, duplicating requests, or confirming sheets.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShellRotationTest {
    @get:Rule val composeAwake = ComposeAwake()
    @get:Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val made = mutableListOf<ActivityController<ComponentActivity>>()

    @Before
    fun start() {
        CoreHttp.dress = { it.addInterceptor { throw java.io.IOException("no public services in this test") } }
        standIn.start()
        runBlocking { app.graph.session.restored() }
    }

    @After
    fun stop() {
        app.graph.resumed.value = false
        app.graph.front.value = false
        for (controller in made) runCatching { if (!controller.get().isDestroyed) controller.pause().stop().destroy() }
        made.clear()
        frames(100)
        CoreHttp.dress = {}
        runCatching { app.graph.nexus?.stop() }
        standIn.stop()
    }

    private fun frames(millis: Long = 50) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    private fun ask(request: RecordedRequest): String? =
        Regex("\"ask\"\\s*:\\s*\"([a-z_]+)\"").find(request.body?.utf8().orEmpty())?.groupValues?.get(1)

    private fun replyWith(result: JsonObject): MockResponse {
        val sample = Core.nexusStandIn(buildJsonObject {
            put("backend", BackendStandIn.BACKEND_ID)
            put("account", standIn.account)
            put("ids", JsonArray(emptyList()))
            put("count", 1)
            put("life", 1)
            put("kind", "requests_queue_empty")
        })
        val receipt = Json.parseToJsonElement(sample.bytes.decodeToString()).jsonObject.getValue("done").jsonObject.getValue("receipt")
        val body = buildJsonObject {
            put("done", buildJsonObject {
                put("result", result)
                put("receipt", receipt)
            })
        }.toString()
        return MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(body).build()
    }

    private fun albumViewJson(release: String, artistId: String, title: String, artist: String, requested: Boolean) = buildJsonObject {
        put("album", release)
        put("artist_id", artistId)
        put("title", title)
        put("artist", artist)
        put("year", "2024")
        put("cover", "")
        put("requested", requested)
        put("kind", "album")
        put("soundtrack", false)
    }

    private fun artistViewJson(artistId: String, name: String) = buildJsonObject {
        put("id", artistId)
        put("name", name)
        put("about", "made-up band")
        put("cover", "")
    }

    private fun composeRoots(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { composeRoots(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)

    private fun activityNodes(activity: ComponentActivity): List<SemanticsNode> =
        composeRoots(activity.window.decorView).flatMap { walk(it.semanticsOwner.rootSemanticsNode) }

    private fun allNodes(activity: ComponentActivity): List<SemanticsNode> {
        val out = activityNodes(activity).toMutableList()
        val dialog = ShadowDialog.getLatestDialog()
        if (dialog != null && dialog.isShowing) {
            dialog.window?.decorView?.let { out += composeRoots(it).flatMap { r -> walk(r.semanticsOwner.rootSemanticsNode) } }
        }
        return out
    }

    private fun texts(node: SemanticsNode): List<String> =
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
            listOfNotNull(node.config.getOrNull(SemanticsProperties.EditableText)?.text)

    private fun allLabels(activity: ComponentActivity): List<String> = allNodes(activity).flatMap(::texts)

    private fun layoutWindow(activity: ComponentActivity, w: Int, h: Int) {
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, w, h)
        composeRoots(decor).forEach { it.measureAndLayoutForTest() }
    }

    private fun <T : Any> waitFor(activity: ComponentActivity, label: String = "condition", what: () -> T?): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        while (System.nanoTime() < deadline) {
            frames(50)
            composeRoots(activity.window.decorView).forEach { it.measureAndLayoutForTest() }
            what()?.let { return it }
            Thread.sleep(15)
        }
        throw AssertionError(
            "Timed out waiting for $label; liveEndpoint=${app.graph.requestsRouter.liveEndpoint.value != null}, " +
                "account=${app.graph.accounts.state.value != null}, labels=${allLabels(activity).take(30)}",
        )
    }

    private fun mountShell(controller: ActivityController<ComponentActivity>, w: Int = 360, h: Int = 640, fontScale: Float = 1f) {
        val activity = controller.get()
        activity.setContent {
            val base = LocalDensity.current
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(
                    LocalDensity provides Density(base.density, fontScale),
                    LocalToasts provides app.graph.toasts,
                ) {
                    Shell(app.graph)
                }
            }
        }
        frames(200)
        layoutWindow(activity, w, h)
        waitFor(activity, "Search tab + liveEndpoint") {
            Unit.takeIf { "Search" in allLabels(activity) && app.graph.requestsRouter.liveEndpoint.value != null }
        }
    }

    private fun launchMain(): ActivityController<ComponentActivity> {
        standIn.signIn(app)
        app.graph.front.value = true
        app.graph.resumed.value = true
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        mountShell(controller)
        return controller
    }

    private fun recreateWithFontScale(controller: ActivityController<ComponentActivity>, fontScale: Float): ActivityController<ComponentActivity> {
        val kept = Bundle()
        controller.saveInstanceState(kept).pause().stop().destroy()
        val again = Robolectric.buildActivity(ComponentActivity::class.java).setup(kept)
        made += again
        mountShell(again, fontScale = fontScale)
        return again
    }

    private fun rotate(controller: ActivityController<ComponentActivity>, landscape: Boolean) {
        val w = if (landscape) 640 else 360
        val h = if (landscape) 360 else 640
        val orient = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        RuntimeEnvironment.setQualifiers("w${w}dp-h${h}dp-${if (landscape) "land" else "port"}-mdpi")
        val activity = controller.get()
        val cfg = Configuration(activity.resources.configuration).apply {
            screenWidthDp = w
            screenHeightDp = h
            orientation = orient
        }
        activity.onConfigurationChanged(cfg)
        layoutWindow(activity, w, h)
        frames(300)
        layoutWindow(activity, w, h)
    }

    private fun tapNode(activity: ComponentActivity, predicate: (SemanticsNode) -> Boolean) {
        val node = waitFor(activity) { allNodes(activity).firstOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null && predicate(it) } }
        node.config[SemanticsActions.OnClick].action!!.invoke()
        frames(200)
    }

    private fun tapTab(activity: ComponentActivity, label: String) {
        tapNode(activity) { label in texts(it) }
    }

    private fun findField(activity: ComponentActivity): SemanticsNode? =
        allNodes(activity).firstOrNull { it.config.getOrNull(SemanticsActions.SetText) != null }

    private fun fieldText(activity: ComponentActivity): String =
        findField(activity)?.config?.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun typeIntoField(activity: ComponentActivity, text: String) {
        val field = waitFor(activity) { findField(activity) }
        field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text))
        frames(600)
    }

    private fun lazyNode(activity: ComponentActivity): SemanticsNode? =
        activityNodes(activity).firstOrNull {
            it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null
        }

    private fun verticalScrollRange(activity: ComponentActivity) =
        lazyNode(activity)?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)

    private fun verticalScrollValue(activity: ComponentActivity): Float =
        verticalScrollRange(activity)?.value() ?: -1f

    private fun lazySummary(activity: ComponentActivity): String {
        val node = lazyNode(activity) ?: return "no-lazy"
        val r = node.config[SemanticsProperties.VerticalScrollAxisRange]
        val v = r.value()
        val m = r.maxValue()
        val children = node.children.map { c ->
            val lbl = walk(c).flatMap(::texts).firstOrNull { it.isNotBlank() } ?: "?"
            "$lbl@${c.boundsInRoot.top.toInt()}..${c.boundsInRoot.bottom.toInt()}"
        }
        return "val=$v max=$m canFwd=${m > v} box=${node.boundsInRoot.left.toInt()},${node.boundsInRoot.top.toInt()}..${node.boundsInRoot.right.toInt()},${node.boundsInRoot.bottom.toInt()} kids=${children.take(10)}"
    }

    private fun chipSelected(activity: ComponentActivity, label: String): Boolean? =
        activityNodes(activity).firstOrNull {
            label in texts(it) && it.config.getOrNull(SemanticsProperties.Selected) != null
        }?.config?.getOrNull(SemanticsProperties.Selected)

    /** In portrait the bottom bar sits horizontally (same y for Home & Search); in short landscape
     *  SideRail sits vertically (same x for Home & Search). Proves the layout branch actually switched. */
    private fun isSideRailShown(activity: ComponentActivity): Boolean {
        val nodes = activityNodes(activity)
        val home = nodes.firstOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null && "Home" in texts(it) } ?: return false
        val search = nodes.firstOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null && "Search" in texts(it) } ?: return false
        return kotlin.math.abs(home.boundsInRoot.left - search.boundsInRoot.left) < 5f &&
            kotlin.math.abs(home.boundsInRoot.top - search.boundsInRoot.top) > 20f
    }

    @Test
    fun searchWordsResultsMarksChipAndTabSurvivePortraitShortLandscapePortrait() {
        val releaseAsked = "5e1f0000-0000-4000-8000-000000004101"
        val releaseOpen = "5e1f0000-0000-4000-8000-000000004102"
        val artistId = "5e1f0000-0000-4000-8000-000000000041"
        val findReleasesCalls = AtomicInteger(0)
        val findArtistsCalls = AtomicInteger(0)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_releases" -> {
                    findReleasesCalls.incrementAndGet()
                    replyWith(buildJsonObject {
                        put("answer", "found_releases")
                        put("albums", buildJsonArray {
                            add(albumViewJson(releaseAsked, artistId, "Orchard", "Finch", requested = true))
                            add(albumViewJson(releaseOpen, artistId, "Tides", "Finch", requested = false))
                        })
                        put("singles", buildJsonArray {})
                        put("next", JsonNull)
                    })
                }
                "find_artists" -> {
                    findArtistsCalls.incrementAndGet()
                    replyWith(buildJsonObject {
                        put("answer", "found_artists")
                        put("artists", buildJsonArray {})
                        put("next", JsonNull)
                    })
                }
                "asked_history" -> replyWith(buildJsonObject {
                    put("answer", "asked_history")
                    put("rows", buildJsonArray {
                        add(buildJsonObject {
                            put("release", releaseAsked)
                            put("artist_id", artistId)
                            put("title", "Orchard")
                            put("artist", "Finch")
                            put("cover", "")
                            put("asked_ms", 1_700_000_000_001L)
                        })
                    })
                    put("next", JsonNull)
                })
                "queue" -> standIn.feature("requests_queue_empty")
                else -> standIn.feature("requests_ready")
            }
        }
        val controller = launchMain()
        val activity = controller.get()
        assertFalse("starts in portrait BottomBar layout", isSideRailShown(activity))

        tapTab(activity, "Search")
        typeIntoField(activity, "Orchard")
        // Wait for the whole initial Core.pageSearch (both find_releases AND find_artists) to complete
        // before rotating, so an in-flight find_artists from the initial typing is not miscounted.
        waitFor(activity, "initial search complete") {
            Unit.takeIf {
                findReleasesCalls.get() == 1 && findArtistsCalls.get() == 1 &&
                    allLabels(activity).any { "Requested" in it } &&
                    allLabels(activity).any { "Request \u201cTides\u201d" in it }
            }
        }
        tapNode(activity) { "Albums" in texts(it) }
        frames(200)
        val albumsSelectedBefore = activityNodes(activity).first { "Albums" in texts(it) }.config.getOrNull(SemanticsProperties.Selected)
        assertEquals(true, albumsSelectedBefore)

        // Portrait -> short landscape (sideways = true)
        rotate(controller, landscape = true)
        assertTrue("short landscape must switch to SideRail layout", isSideRailShown(activity))
        assertEquals("Search words must survive portrait -> short landscape", "Orchard", fieldText(activity))
        assertEquals("Albums chip must stay selected in landscape", true, chipSelected(activity, "Albums"))
        assertTrue("Requested mark must survive portrait -> short landscape", allLabels(activity).any { "Requested" in it })
        assertTrue("Askable plus must survive portrait -> short landscape", allLabels(activity).any { "Request \u201cTides\u201d" in it })
        assertEquals("Search tab must stay selected in landscape", true,
            activityNodes(activity).first { it.config.getOrNull(SemanticsActions.OnClick) != null && "Search" in texts(it) }.config.getOrNull(SemanticsProperties.Selected))
        assertEquals("moving Pages to SideRail must NOT call find_releases again", 1, findReleasesCalls.get())
        assertEquals("moving Pages to SideRail must NOT call find_artists again", 1, findArtistsCalls.get())
        // SideRail padding / bounds check: Search field sits to the right of the 80dp SideRail.
        val sideRailRight = activityNodes(activity).first { it.config.getOrNull(SemanticsActions.OnClick) != null && "Home" in texts(it) }.boundsInRoot.right
        val fieldBoundsLand = checkNotNull(findField(activity)).boundsInRoot
        assertTrue("Search field must sit to the right of SideRail (left=${fieldBoundsLand.left}, railRight=$sideRailRight)",
            fieldBoundsLand.left >= sideRailRight - 1f)

        // Short landscape -> portrait (sideways = false)
        rotate(controller, landscape = false)
        assertFalse("back in portrait BottomBar layout", isSideRailShown(activity))
        assertEquals("Search words must survive short landscape -> portrait", "Orchard", fieldText(activity))
        assertEquals("Albums chip must stay selected back in portrait", true, chipSelected(activity, "Albums"))
        assertTrue("Requested mark must survive back to portrait", allLabels(activity).any { "Requested" in it })
        assertTrue("Askable plus must survive back to portrait", allLabels(activity).any { "Request \u201cTides\u201d" in it })
        assertEquals("moving Pages back to BottomBar must NOT call find_releases again", 1, findReleasesCalls.get())
        assertEquals("moving Pages back to BottomBar must NOT call find_artists again", 1, findArtistsCalls.get())
        // BottomBar padding / bounds check: full-width Search field sits above BottomBar.
        val bottomBarTop = activityNodes(activity).first { it.config.getOrNull(SemanticsActions.OnClick) != null && "Home" in texts(it) }.boundsInRoot.top
        val fieldBoundsPort = checkNotNull(findField(activity)).boundsInRoot
        assertTrue("Search field returns to full-width left margin in portrait (left=${fieldBoundsPort.left})", fieldBoundsPort.left < 40f)
        assertTrue("Search field sits above BottomBar (bottom=${fieldBoundsPort.bottom}, barTop=$bottomBarTop)", fieldBoundsPort.bottom < bottomBarTop)
    }

    @Test
    fun openArtistPageStackAndKeptSearchSurviveRotationBothDirections() {
        val artistId = "5e1f0000-0000-4000-8000-000000000042"
        // 24 albums = 12 rows in 2-col portrait and 6 rows in 4-col short landscape, so the page
        // stays genuinely scrollable in both layouts (no clamping to a short list).
        val releases = (1..24).map { idx ->
            "5e1f0000-0000-4000-8000-0000000042%02d".format(idx) to "Orchard $idx"
        }
        val findReleasesCalls = AtomicInteger(0)
        val findArtistsCalls = AtomicInteger(0)
        val artistCalls = AtomicInteger(0)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_releases" -> {
                    findReleasesCalls.incrementAndGet()
                    replyWith(buildJsonObject {
                        put("answer", "found_releases")
                        put("albums", buildJsonArray { add(albumViewJson(releases[0].first, artistId, releases[0].second, "Finch", requested = false)) })
                        put("singles", buildJsonArray {})
                        put("next", JsonNull)
                    })
                }
                "find_artists" -> {
                    findArtistsCalls.incrementAndGet()
                    replyWith(buildJsonObject {
                        put("answer", "found_artists")
                        put("artists", buildJsonArray { add(artistViewJson(artistId, "Finch")) })
                        put("next", JsonNull)
                    })
                }
                "known_artist" -> {
                    artistCalls.incrementAndGet()
                    replyWith(buildJsonObject {
                        put("answer", "known_artist")
                        put("artist", buildJsonArray { add(JsonPrimitive(7)); add(JsonPrimitive("Finch")) })
                    })
                }
                "albums_of" -> {
                    artistCalls.incrementAndGet()
                    replyWith(buildJsonObject {
                        put("answer", "albums_of")
                        put("albums", buildJsonArray {
                            for ((id, title) in releases) {
                                add(buildJsonObject {
                                    put("album", albumViewJson(id, artistId, title, "Finch", requested = false))
                                    put("have", false)
                                })
                            }
                        })
                        put("next", JsonNull)
                    })
                }
                "releases_of" -> {
                    artistCalls.incrementAndGet()
                    replyWith(buildJsonObject {
                        put("answer", "releases_of")
                        put("releases", buildJsonArray {
                            for ((id, title) in releases) {
                                add(buildJsonObject {
                                    put("album", albumViewJson(id, artistId, title, "Finch", requested = false))
                                    put("have", false)
                                })
                            }
                        })
                        put("next", JsonNull)
                    })
                }
                "asked_history" -> replyWith(buildJsonObject {
                    put("answer", "asked_history")
                    put("rows", buildJsonArray {})
                    put("next", JsonNull)
                })
                "queue" -> standIn.feature("requests_queue_empty")
                else -> standIn.feature("requests_ready")
            }
        }
        val controller = launchMain()
        val activity = controller.get()

        tapTab(activity, "Search")
        typeIntoField(activity, "Finch")
        waitFor(activity, "initial Finch search complete") {
            Unit.takeIf {
                findReleasesCalls.get() == 1 && findArtistsCalls.get() == 1 &&
                    allLabels(activity).any { "Request \u201cOrchard 1\u201d" in it }
            }
        }
        tapNode(activity) { "Artists" in texts(it) }
        waitFor(activity) {
            activityNodes(activity).firstOrNull {
                it.config.getOrNull(SemanticsActions.OnClick) != null &&
                    it.config.getOrNull(SemanticsActions.SetText) == null &&
                    "Finch" in texts(it)
            }
        }
        tapNode(activity) { it.config.getOrNull(SemanticsActions.SetText) == null && "Finch" in texts(it) }
        waitFor(activity) { Unit.takeIf { allLabels(activity).any { "Add artist" in it } && allLabels(activity).any { "Orchard 1" in it } } }

        // Scroll past Hero + "Add artist" so scroll state can be verified across rotation.
        for (step in 0 until 20) {
            if ("Add artist" !in allLabels(activity)) break
            val scroll = activityNodes(activity).firstOrNull {
                it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null &&
                    it.config.getOrNull(SemanticsActions.ScrollBy) != null
            }
            scroll?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f, 80f)
            frames(100)
            layoutWindow(activity, 360, 640)
        }
        assertFalse("precondition: artist page must be scrolled past Add artist", "Add artist" in allLabels(activity))
        assertTrue("precondition: Finch title shown in TitleBar when scrolled", "Finch" in allLabels(activity))
        val scrollBefore = verticalScrollValue(activity)
        val sumBefore = lazySummary(activity)
        assertTrue("precondition: scroll state must be past Hero ($sumBefore)", scrollBefore >= 500f)

        val artistCallsBefore = artistCalls.get()

        // Rotate portrait -> short landscape -> portrait while on OutsideArtistPage.
        // Page stack ("Finch" shown, no search field) stays on top both before and after the fix;
        // scroll state, zero page reload, and kept Search on Back are what the fix preserves.
        rotate(controller, landscape = true)
        val labelsLand = allLabels(activity)
        val scrollLand = verticalScrollValue(activity)
        val sumLand = lazySummary(activity)
        val artistCallsLand = artistCalls.get()
        assertTrue("short landscape switches to SideRail", isSideRailShown(activity))
        assertTrue("artist page stack stays on top in landscape", "Finch" in labelsLand && findField(activity) == null)
        assertEquals(
            "artist page scroll state must stay identical in landscape (before=[$sumBefore], land=[$sumLand])",
            scrollBefore,
            scrollLand,
            1f,
        )
        assertTrue("Orchard 1 remains visible at top in landscape ($sumLand)", "Orchard 1" in labelsLand)
        assertEquals("moving Pages must NOT reload OutsideArtistPage in landscape", artistCallsBefore, artistCallsLand)

        rotate(controller, landscape = false)
        val labelsBack = allLabels(activity)
        val scrollBack = verticalScrollValue(activity)
        val sumBack = lazySummary(activity)
        assertTrue("artist page stack stays on top back in portrait", "Finch" in labelsBack && findField(activity) == null)
        assertEquals(
            "artist page scroll state must stay identical back in portrait (before=[$sumBefore], land=[$sumLand], back=[$sumBack])",
            scrollBefore,
            scrollBack,
            1f,
        )
        assertEquals("moving Pages back must NOT reload OutsideArtistPage", artistCallsBefore, artistCalls.get())

        // Press Back -> kept Search ("Finch") and its chip must still be intact with zero extra search calls!
        activity.onBackPressedDispatcher.onBackPressed()
        waitFor(activity, "kept Search and ChipRow after Back") {
            Unit.takeIf { fieldText(activity) == "Finch" && chipSelected(activity, "Artists") != null }
        }
        assertEquals("kept search words must survive rotation while artist page was on top", "Finch", fieldText(activity))
        assertEquals("Artists chip must survive rotation while artist page was on top", true, chipSelected(activity, "Artists"))
        assertEquals("returning to kept Search must NOT re-ask find_releases", 1, findReleasesCalls.get())
        assertEquals("returning to kept Search must NOT re-ask find_artists", 1, findArtistsCalls.get())
    }

    @Test
    fun openBatchBoxWithTypedTextSurvivesRotationBothDirections() {
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "pending" -> replyWith(buildJsonObject {
                    put("answer", "pending")
                    put("albums", buildJsonArray {})
                    put("next", JsonNull)
                })
                "asked_history" -> replyWith(buildJsonObject {
                    put("answer", "asked_history")
                    put("rows", buildJsonArray {})
                    put("next", JsonNull)
                })
                "queue" -> standIn.feature("requests_queue_empty")
                else -> standIn.feature("requests_ready")
            }
        }
        val controller = launchMain()
        val activity = controller.get()

        tapTab(activity, "Library")
        tapNode(activity) { "Requests" in texts(it) }
        waitFor(activity) { Unit.takeIf { allLabels(activity).any { "Request a batch" in it } } }
        tapNode(activity) { texts(it).any { t -> "Request a batch" in t } }
        waitFor(activity) { Unit.takeIf { ShadowDialog.getLatestDialog()?.isShowing == true && findField(activity) != null } }
        typeIntoField(activity, "Finch | Orchard | Song")
        assertEquals("Finch | Orchard | Song", fieldText(activity))

        // Rotate portrait -> short landscape -> portrait
        rotate(controller, landscape = true)
        assertTrue("short landscape switches to SideRail", isSideRailShown(activity))
        assertTrue("Batch dialog must stay open in short landscape", ShadowDialog.getLatestDialog()?.isShowing == true)
        assertEquals("Batch typed text must survive portrait -> short landscape", "Finch | Orchard | Song", fieldText(activity))

        rotate(controller, landscape = false)
        assertTrue("Batch dialog must stay open back in portrait", ShadowDialog.getLatestDialog()?.isShowing == true)
        assertEquals("Batch typed text must survive short landscape -> portrait", "Finch | Orchard | Song", fieldText(activity))
    }

    @Test
    fun inFlightRequestNotAskedTwiceAndOpenConfirmSheetNotConfirmedOrLostByRotation() {
        val release = "5e1f0000-0000-4000-8000-000000004301"
        val artistId = "5e1f0000-0000-4000-8000-000000000043"
        val beginCount = AtomicInteger(0)
        val findReleasesCalls = AtomicInteger(0)
        val findArtistsCalls = AtomicInteger(0)
        val releaseAfter = CountDownLatch(1)
        val afterEntered = CountDownLatch(1)
        val requested = AtomicBoolean(false)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_releases" -> {
                    findReleasesCalls.incrementAndGet()
                    replyWith(buildJsonObject {
                        put("answer", "found_releases")
                        put("albums", buildJsonArray { add(albumViewJson(release, artistId, "Tides", "Finch", requested = requested.get())) })
                        put("singles", buildJsonArray {})
                        put("next", JsonNull)
                    })
                }
                "find_artists" -> {
                    findArtistsCalls.incrementAndGet()
                    replyWith(buildJsonObject {
                        put("answer", "found_artists")
                        put("artists", buildJsonArray {})
                        put("next", JsonNull)
                    })
                }
                "find_any" -> replyWith(buildJsonObject {
                    put("answer", "found_any")
                    put("albums", buildJsonArray { add(albumViewJson(release, artistId, "Tides", "Finch", requested = requested.get())) })
                    put("next", JsonNull)
                })
                "asked_history" -> replyWith(buildJsonObject {
                    put("answer", "asked_history")
                    put("rows", buildJsonArray {})
                    put("next", JsonNull)
                })
                "begin" -> {
                    beginCount.incrementAndGet()
                    replyWith(buildJsonObject { put("answer", "begun"); put("job", 91) })
                }
                "after" -> {
                    afterEntered.countDown()
                    releaseAfter.await(15, TimeUnit.SECONDS)
                    requested.set(true)
                    replyWith(buildJsonObject {
                        put("answer", "done")
                        put("result", buildJsonObject { put("done", "requested"); put("placed", true) })
                    })
                }
                "queue" -> standIn.feature("requests_queue_empty")
                else -> standIn.feature("requests_ready")
            }
        }
        val controller = launchMain()
        val activity = controller.get()
        try {
            tapTab(activity, "Search")
            typeIntoField(activity, "Tides")
            waitFor(activity, "initial Tides search complete") {
                Unit.takeIf {
                    findReleasesCalls.get() == 1 && findArtistsCalls.get() == 1 &&
                        allLabels(activity).any { "Request \u201cTides\u201d" in it }
                }
            }

            // Part A: open confirmation sheet, rotate portrait -> short landscape -> portrait.
            tapNode(activity) { "Request \u201cTides\u201d" in texts(it) }
            waitFor(activity) { Unit.takeIf { "Ask for this album?" in allLabels(activity) } }
            assertEquals("no Begin before confirm", 0, beginCount.get())

            rotate(controller, landscape = true)
            assertTrue("confirm sheet must stay open in short landscape", "Ask for this album?" in allLabels(activity))
            assertEquals("rotation must NOT confirm the open sheet", 0, beginCount.get())
            assertEquals("Search behind sheet must NOT be wiped in landscape", "Tides", fieldText(activity))
            assertEquals("rotation behind open sheet must NOT re-ask find_releases", 1, findReleasesCalls.get())
            assertEquals("rotation behind open sheet must NOT re-ask find_artists", 1, findArtistsCalls.get())

            rotate(controller, landscape = false)
            assertTrue("confirm sheet must stay open back in portrait", "Ask for this album?" in allLabels(activity))
            assertEquals("rotation back must NOT confirm the open sheet", 0, beginCount.get())
            assertEquals("rotation back must NOT re-ask find_releases", 1, findReleasesCalls.get())
            assertEquals("rotation back must NOT re-ask find_artists", 1, findArtistsCalls.get())

            // Part B: confirm -> enters "Asking…", rotate both directions while in flight -> NOT asked twice.
            tapNode(activity) { "Request" in texts(it) }
            assertTrue("request must reach After", afterEntered.await(15, TimeUnit.SECONDS))
            waitFor(activity) { Unit.takeIf { allLabels(activity).any { "Asking" in it } } }
            assertEquals(1, beginCount.get())

            rotate(controller, landscape = true)
            assertEquals("Search words survive while Asking…", "Tides", fieldText(activity))
            assertTrue("Asking… stays shown in short landscape", allLabels(activity).any { "Asking" in it })
            assertEquals("rotation while Asking… must NOT send a second Begin", 1, beginCount.get())
            assertEquals("rotation while Asking… must NOT re-ask find_releases", 1, findReleasesCalls.get())
            assertEquals("rotation while Asking… must NOT re-ask find_artists", 1, findArtistsCalls.get())

            rotate(controller, landscape = false)
            assertEquals("Search words survive back in portrait while Asking…", "Tides", fieldText(activity))
            assertEquals("rotation back while Asking… must NOT send a second Begin", 1, beginCount.get())
            assertEquals("rotation back while Asking… must NOT re-ask find_releases", 1, findReleasesCalls.get())
            assertEquals("rotation back while Asking… must NOT re-ask find_artists", 1, findArtistsCalls.get())

            releaseAfter.countDown()
            waitFor(activity) { Unit.takeIf { allLabels(activity).any { "Requested" in it } } }
            assertEquals("only one Begin total", 1, beginCount.get())
        } finally {
            releaseAfter.countDown()
        }
    }

    @Test
    fun activityRecreationOnFontScaleChangeKeepsSearchWordsResultsAndBatchBox() {
        val releaseAsked = "5e1f0000-0000-4000-8000-000000004401"
        val releaseOpen = "5e1f0000-0000-4000-8000-000000004402"
        val artistId = "5e1f0000-0000-4000-8000-000000000044"
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_releases" -> replyWith(buildJsonObject {
                    put("answer", "found_releases")
                    put("albums", buildJsonArray {
                        add(albumViewJson(releaseAsked, artistId, "Orchard", "Finch", requested = true))
                        add(albumViewJson(releaseOpen, artistId, "Tides", "Finch", requested = false))
                    })
                    put("singles", buildJsonArray {})
                    put("next", JsonNull)
                })
                "find_artists" -> replyWith(buildJsonObject {
                    put("answer", "found_artists")
                    put("artists", buildJsonArray {})
                    put("next", JsonNull)
                })
                "pending" -> replyWith(buildJsonObject {
                    put("answer", "pending")
                    put("albums", buildJsonArray {})
                    put("next", JsonNull)
                })
                "asked_history" -> replyWith(buildJsonObject {
                    put("answer", "asked_history")
                    put("rows", buildJsonArray {
                        add(buildJsonObject {
                            put("release", releaseAsked)
                            put("artist_id", artistId)
                            put("title", "Orchard")
                            put("artist", "Finch")
                            put("cover", "")
                            put("asked_ms", 1_700_000_000_001L)
                        })
                    })
                    put("next", JsonNull)
                })
                "queue" -> standIn.feature("requests_queue_empty")
                else -> standIn.feature("requests_ready")
            }
        }
        val first = launchMain()
        val a1 = first.get()

        // 1. Search words, Albums chip, results and marks survive full Activity recreation (fontScale change).
        tapTab(a1, "Search")
        typeIntoField(a1, "Orchard")
        waitFor(a1) { Unit.takeIf { allLabels(a1).any { "Requested" in it } && allLabels(a1).any { "Request \u201cTides\u201d" in it } } }
        tapNode(a1) { "Albums" in texts(it) }
        frames(200)

        val second = recreateWithFontScale(first, fontScale = 1.3f)
        val a2 = second.get()
        assertEquals("Search words must survive Activity recreation on fontScale change", "Orchard", fieldText(a2))
        assertEquals("Albums chip must survive Activity recreation", true, chipSelected(a2, "Albums"))
        waitFor(a2, "restored Search results after fontScale recreation") {
            Unit.takeIf { allLabels(a2).any { "Requested" in it } && allLabels(a2).any { "Request \u201cTides\u201d" in it } }
        }

        // 2. Open Batch box and its typed text survive full Activity recreation (rememberSaveable + rememberTextFieldState).
        tapTab(a2, "Library")
        tapNode(a2) { "Requests" in texts(it) }
        waitFor(a2) { Unit.takeIf { allLabels(a2).any { "Request a batch" in it } } }
        tapNode(a2) { texts(it).any { t -> "Request a batch" in t } }
        waitFor(a2) { Unit.takeIf { ShadowDialog.getLatestDialog()?.isShowing == true && findField(a2) != null } }
        typeIntoField(a2, "Finch | Orchard | Song")
        assertEquals("Finch | Orchard | Song", fieldText(a2))

        val third = recreateWithFontScale(second, fontScale = 1.0f)
        val a3 = third.get()
        waitFor(a3, "Batch box restored across Activity recreation") {
            Unit.takeIf { ShadowDialog.getLatestDialog()?.isShowing == true && findField(a3) != null }
        }
        assertEquals("Batch typed text must survive Activity recreation", "Finch | Orchard | Song", fieldText(a3))
    }
}
