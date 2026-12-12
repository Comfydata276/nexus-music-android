package org.medianexus.music.ui.link

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.R
import org.medianexus.music.Toasts
import org.medianexus.music.ui.link.HostFixtures as F
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.parts.Cover
import org.medianexus.music.ui.parts.CoverShape
import org.medianexus.music.ui.parts.IconButton
import org.medianexus.music.ui.parts.Slider
import org.medianexus.music.ui.parts.ToastHost
import org.medianexus.music.ui.player.BigPlay
import org.medianexus.music.ui.player.MiniPlayerFace
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.Theme
import org.medianexus.music.ui.theme.ThemeColors
import org.medianexus.music.ui.theme.themeNamed
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Every state of design D2 3.1 drawn from fixtures, as PNGs for looking at (not compared):
 * a small phone and a large one, two themes, and the small phone with large type. The parts
 * are the app's own; the player and the sheet around them are drawn as the app lays them out.
 * Written to `app/build/shots/p25`, only when asked:
 * `scripts/dx env NEXUS_SHOTS=1 ./gradlew --no-daemon :app:testDebugUnitTest --tests '*HostScreensShotsTest'`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class)
class HostScreensShotsTest {
    @get:Rule val composeAwake = ComposeAwake()
    private class Size(val name: String, val qualifiers: String, val font: Float = 1f)

    private class Scene(val name: String, val crop: Boolean, val content: @Composable () -> Unit)

    private val sizes = listOf(
        Size("small", "w360dp-h640dp-xhdpi"),
        Size("large", "w412dp-h915dp-xxhdpi"),
        Size("small-bigtext", "w360dp-h640dp-xhdpi", font = 1.3f),
    )
    private val themes = listOf(themeNamed("Violet"), themeNamed("Graphite"))

    private val scenes = listOf(
        Scene("mini-there", crop = true) { Mini(F.there) },
        Scene("mini-there-phone", crop = true) { Mini(F.phoneHost) },
        Scene("mini-held", crop = true) { Mini(F.held) },
        Scene("mini-trouble", crop = true) { Mini(F.notAnswering) },
        Scene("mini-here", crop = true) { Mini(F.here) },
        Scene("mini-nobody", crop = true) { Mini(F.nobody) },
        Scene("mini-alone", crop = true) { Mini(F.alone) },
        Scene("player-there", crop = false) { Player(F.there) },
        Scene("player-there-phone", crop = false) { Player(F.phoneHost) },
        Scene("player-held", crop = false) { Player(F.held) },
        Scene("player-here", crop = false) { Player(F.here, local = true) },
        Scene("player-not-answering", crop = false) { Player(F.notAnswering) },
        Scene("player-could-not", crop = false) { Player(F.couldNot) },
        Scene("player-did-not-get", crop = false) { Player(F.didNotGet) },
        Scene("player-did-not-get-here", crop = false) { Player(F.didNotGetHere, local = true) },
        Scene("player-cannot-start", crop = false) { Player(F.cannotStart) },
        Scene("player-car-not-answering", crop = false) { Player(F.carNotAnswering) },
        Scene("sheet-there", crop = false) { Sheet(F.there) },
        Scene("sheet-held", crop = false) { Sheet(F.held) },
        Scene("sheet-here", crop = false) { Sheet(F.here) },
        Scene("sheet-nobody", crop = false) { Sheet(F.nobody) },
        Scene("sheet-moving", crop = false) { Sheet(F.moving) },
        Scene("sheet-could-not-move", crop = false) {
            Sheet(F.here, notice = "Living room PC didn't start in time, so this phone was left playing.")
        },
        Scene("sheet-nothing-to-play", crop = false) { Sheet(F.nobody, notice = "Nothing to play on Living room PC.") },
        Scene("sheet-alone", crop = false) { Sheet(F.alone) },
        Scene("sheet-signed-in", crop = false) { Sheet(F.there, "Ashwini Ramaswamy-Okonkwo (ashwini.ramaswamy-okonkwo@example.org)") },
        Scene("queue-last-played", crop = true) { Queue("STUDY-LAPTOP") },
        Scene("queue-last-played-unnamed", crop = true) { Queue(null) },
        Scene("settings-server-off", crop = true) { Settings(F.SERVER_OFF) },
        Scene("settings-server-old", crop = true) { Settings(F.SERVER_OLD) },
    )

    @Test
    fun everyStateIsDrawn() {
        org.junit.Assume.assumeTrue("NEXUS_SHOTS=1 draws them", System.getenv("NEXUS_SHOTS") == "1")
        val out = File("build/shots/p25").apply { mkdirs() }
        var written = 0
        for (size in sizes) {
            RuntimeEnvironment.setQualifiers(size.qualifiers)
            RuntimeEnvironment.setFontScale(size.font)
            for (theme in themes) {
                if (size.font != 1f && theme != themes[0]) continue
                for (scene in scenes) {
                    val file = File(out, "${scene.name}-${size.name}-${theme.name.lowercase()}.png")
                    shoot(theme, scene, file)
                    written++
                }
            }
        }
        RuntimeEnvironment.setFontScale(1f)
        assertTrue(written > 0)
    }

    private fun shoot(theme: ThemeColors, scene: Scene, file: File) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val bounds = mutableStateOf<Rect?>(null)
        activity.setContent {
          androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalInspectionMode provides true) {
            NexusTheme(theme) {
                Box(Modifier.fillMaxSize().background(Theme.colors.base)) {
                    Box(
                        (if (scene.crop) Modifier.fillMaxWidth().align(Alignment.Center) else Modifier.fillMaxSize())
                            .onGloballyPositioned { bounds.value = it.boundsInRoot() },
                    ) { scene.content() }
                }
            }
          }
        }
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS)
        val view = activity.window.decorView
        val whole = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(whole))
        val shot = bounds.value?.takeIf { scene.crop }?.let { rect ->
            val pad = (12 * view.resources.displayMetrics.density).toInt()
            val top = (rect.top.toInt() - pad).coerceAtLeast(0)
            val bottom = (rect.bottom.toInt() + pad).coerceAtMost(whole.height)
            Bitmap.createBitmap(whole, 0, top, whole.width, bottom - top)
        } ?: whole
        file.outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        controller.pause().stop().destroy()
        // What that leaves Compose to do, run now: left queued, Robolectric drops it and Compose's
        // main dispatcher waits for ever, for every later test in the process (K4).
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
    }
}

private val noPosition = mutableStateOf(95_000L)
private val noDuration = mutableStateOf(199_000L)

@Composable
private fun Mini(host: HostUi) {
    val follows = host.another
    MiniPlayerFace(
        cover = "", title = if (follows) "What Lovers Do" else "Let You Down", artist = if (follows) "Maroon 5" else "NF",
        host = host, status = null, statusIsError = false, liked = false.takeIf { !follows }, onLike = {},
        playing = true, playEnabled = true, onPlayPause = {}, onDevices = {}.takeIf { host.others },
        position = noPosition, duration = noDuration, onOpen = {}, onNext = {}, onPrevious = {},
    )
}

/** Now Playing as the app lays it out (NowPlaying.kt), with the one-host parts in it. */
@Composable
private fun Player(host: HostUi, local: Boolean = false) {
    val colors = Theme.colors
    val held = host.dim
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(R.drawable.ic_chevron_down, "Close", {}, tint = colors.text, iconSize = 26.dp)
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                BasicText("Playing from", style = Theme.type.caption.copy(color = colors.muted), maxLines = 1)
                BasicText(if (local) "Let You Down radio" else "Songs About You", style = Theme.type.label.copy(color = colors.text), maxLines = 1)
            }
            IconButton(R.drawable.ic_ellipsis, "More", {}, tint = colors.text)
        }
        Column(
            Modifier.fillMaxSize().padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Spacer(Modifier.height(8.dp))
            Box(Modifier.weight(1f, fill = false).padding(vertical = 8.dp)) {
                Cover("", Modifier.size(260.dp).clip(RoundedCornerShape(Theme.dimens.radius)), CoverShape.CARD, placeholder = R.drawable.ic_disc_3, large = true)
            }
            Column(Modifier.padding(top = 8.dp, bottom = 8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        BasicText(if (local) "Let You Down" else "What Lovers Do", style = Theme.type.title.copy(color = colors.text, fontWeight = FontWeight.ExtraBold, fontSize = 24.sp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Box(Modifier.heightIn(min = Theme.dimens.touch), contentAlignment = Alignment.CenterStart) {
                            BasicText(if (local) "NF" else "Maroon 5", style = Theme.type.body.copy(color = colors.muted, fontSize = 16.sp))
                        }
                    }
                    IconButton(R.drawable.ic_heart, "Like", {}, iconSize = 26.dp)
                }
                BasicText(if (local) "FLAC · 16-bit · 44.1 kHz" else "", Modifier.fillMaxWidth().padding(top = 4.dp), style = Theme.type.label.copy(color = colors.accentBright))
                Slider(0.48f, "Seek", Modifier.padding(top = 8.dp), onRelease = {}, enabled = !held)
                Row(Modifier.fillMaxWidth()) {
                    BasicText("1:35", style = Theme.type.caption.copy(color = colors.muted))
                    Spacer(Modifier.weight(1f))
                    BasicText("3:19", style = Theme.type.caption.copy(color = colors.muted))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    IconButton(R.drawable.ic_shuffle, "Shuffle", {}, enabled = !held, iconSize = 24.dp)
                    IconButton(R.drawable.ic_prev_fill, "Previous", {}, tint = colors.text, iconSize = 30.dp, modifier = Modifier.size(56.dp), enabled = !held)
                    BigPlay(playing = true, enabled = !held) {}
                    IconButton(R.drawable.ic_next_fill, "Next", {}, tint = colors.text, iconSize = 30.dp, modifier = Modifier.size(56.dp), enabled = !held)
                    IconButton(R.drawable.ic_repeat, "Repeat", {}, enabled = !held, iconSize = 24.dp)
                }
                host.trouble?.let { HostTroubleLine(it, {}) }
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { PlayerDeviceLine(host, {}) }
                    IconButton(R.drawable.ic_moon, "Sleep timer", {}, iconSize = 22.dp)
                    IconButton(R.drawable.ic_mic_vocal, "Lyrics", {})
                    IconButton(R.drawable.ic_list_music, "Queue", {}, tint = colors.text)
                }
            }
        }
    }
}

/** The list in a sheet from the bottom, over a dimmed player. */
@Composable
private fun Sheet(host: HostUi, signedInAs: String = "", notice: String? = null) {
    val colors = Theme.colors
    Box(Modifier.fillMaxSize()) {
        Player(host)
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f)))
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(colors.base),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.padding(vertical = 22.dp).width(32.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(colors.muted))
            HostDevicesList(host, onChoose = {}, signedInAs = signedInAs)
        }
        if (notice != null) {
            val toasts = remember { Toasts() }
            LaunchedEffect(notice) { toasts.show(notice) }
            ToastHost(toasts, Modifier.align(Alignment.BottomCenter))
        }
    }
}

/** The top of the queue with nobody the host. */
@Composable
private fun Queue(by: String?) {
    val colors = Theme.colors
    Column(Modifier.fillMaxWidth()) {
        BasicText("Queue", Modifier.padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp), style = Theme.type.heading.copy(color = colors.text))
        LastPlayedRow(by, "Let You Down", "NF", {})
        BasicText("Now playing", Modifier.padding(horizontal = Theme.dimens.pagePad, vertical = 12.dp), style = Theme.type.label.copy(color = colors.muted))
        BasicText("Homewrecker · sombr", Modifier.padding(horizontal = Theme.dimens.pagePad), style = Theme.type.rowTitle.copy(color = colors.text))
    }
}

/** The account's part of Settings with the one muted line. */
@Composable
private fun Settings(words: String) {
    val colors = Theme.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad)) {
        BasicText("Nexus account", Modifier.padding(vertical = 8.dp), style = Theme.type.section.copy(color = colors.text))
        BasicText("Signed in to your Nexus server", style = Theme.type.rowDetail.copy(color = colors.muted))
        HostSettingsLine(words)
        BasicText("Device name", Modifier.padding(top = 12.dp), style = Theme.type.rowTitle.copy(color = colors.text))
    }
}
