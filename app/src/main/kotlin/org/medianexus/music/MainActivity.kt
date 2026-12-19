package org.medianexus.music

import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import org.medianexus.music.nexus.PhoneLink.VolumeFeedback
import org.medianexus.music.ui.held.heldSeesTouch
import org.medianexus.music.ui.parts.LocalToasts
import org.medianexus.music.ui.parts.ToastHost
import org.medianexus.music.ui.shell.NoticeList
import org.medianexus.music.ui.shell.Shell
import org.medianexus.music.ui.signin.SignInScreen
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.Theme
import org.medianexus.music.ui.theme.themeNamed

class MainActivity : ComponentActivity() {
    private var volumeFeedback by mutableStateOf<VolumeFeedback?>(null)
    private var clearVolume: Job? = null
    private val followedVolumeKeys = FollowedVolumeInput()

    override fun onCreate(savedInstanceState: Bundle?) {
        // The app draws under the system bars, which are see-through, so they show the
        // theme's own colours. Dark only: light icons on them.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        // No grey wash over the three-button bar: the bottom bar is under it.
        window.isNavigationBarContrastEnforced = false
        val graph = graph
        setContent {
            var muted = false
            val level = volumeFeedback?.let { feedback ->
                graph.phoneLink?.let { link ->
                    val snapshot by link.state.collectAsStateWithLifecycle()
                    muted = link.displayedMuted(feedback, snapshot)
                    link.displayedVolume(feedback, snapshot)
                }
            }
            CompositionLocalProvider(LocalToasts provides graph.toasts) { Root(graph, level, muted) }
        }
        // The screens talk to the player only while they can be seen, and only once someone
        // is signed in: before that there's nothing it could play, and binding to it would
        // start the service (and its player) for nothing. It plays on either way.
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                graph.accounts.state.collect { account -> if (account != null) graph.player.connect() else graph.player.release() }
            }
        }
        graph.phoneLink?.let { link ->
            lifecycleScope.launch {
                repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                    link.volumeFeedback.collect(::showVolume)
                }
            }
        }
        // (While in front, a server that couldn't be reached is looked for now and then, so
        // what failed comes back by itself when it's there again: ServerWatch does that
        // itself, the app being in front being one of its reasons to know, and asks at once
        // when the screens come to the front: see onStart.)
    }

    override fun onStart() {
        super.onStart()
        // For the car record (P77): what started the process, and whether the app has been
        // opened since the last update.
        graph.carLog.cause("the person opening the app")
        graph.carLog.opened()
        // On screen: downloads waiting may now be carried on the way Android allows only an
        // app on screen to ask for (see DownloadKeeper).
        org.medianexus.music.downloads.DownloadKeeper.visible = true
        // In front: a server out of reach is asked after now, not at its next turn; and
        // downloads Android paused with a job it stopped may run again (an app on screen may
        // download, and is asked for a job of the kind only it may have).
        graph.checkIfDown()
        // And what the person's other devices have changed meanwhile is picked up, now and
        // every quarter of a minute while the screens stay in front (see Graph.front).
        // (Under the updater's gate: its last look sees the screens come to the front, or its
        // commit came first.)
        org.medianexus.music.update.InstallGate.app.locked { graph.front.value = true }
        // A check if the last was six hours ago or more (update/Updater.kt).
        graph.updates?.inFront()
        graph.accounts.state.value?.downloads?.let { downloads ->
            downloads.stoppedByAndroid(false)
            downloads.refresh()
        }
    }

    override fun onStop() {
        org.medianexus.music.downloads.DownloadKeeper.visible = false
        graph.front.value = false
        graph.player.release()
        super.onStop()
    }

    override fun onDestroy() {
        // Closed for good (not rebuilt) with Android's local-network question up: it will
        // never be answered here, and what waited on it is let go.
        if (isFinishing) graph.localAccess.abandoned()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // The local-network permission may have been given or taken away in the phone's
        // settings meanwhile.
        graph.localAccess.recheck()
        // Back from Android's "install unknown apps" screen, perhaps (update/Updater.kt).
        graph.updates?.permissionMaybeChanged()
        // The one in front now (see Graph.resumed): a sign-in waiting to be finished is.
        graph.resumed.value = true
    }

    override fun onPause() {
        graph.resumed.value = false
        followedVolumeKeys.clear()
        clearVolume?.cancel()
        volumeFeedback = null
        super.onPause()
    }

    // This is Android's public Activity callback. AndroidX marks its implementation restricted.
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handled = followedVolumeKeys.dispatch(event.keyCode, event.action, event.repeatCount > 0, graph.resumed.value) { direction, repeat ->
            graph.adjustFollowedVolume?.invoke(direction, repeat) == true
        }
        return handled || super.dispatchKeyEvent(event)
    }

    private fun showVolume(feedback: VolumeFeedback) {
        volumeFeedback = feedback
        clearVolume?.cancel()
        clearVolume = lifecycleScope.launch {
            delay(2_000)
            volumeFeedback = null
        }
    }
}

/** Keeps a handled key's repeats and release together, even if its target goes away. */
internal class FollowedVolumeInput {
    private val consumed = mutableSetOf<Int>()

    fun clear() = consumed.clear()

    fun dispatch(key: Int, action: Int, repeat: Boolean, visible: Boolean, adjust: (Int, Boolean) -> Boolean): Boolean {
        val direction = when (key) {
            KeyEvent.KEYCODE_VOLUME_UP -> 1
            KeyEvent.KEYCODE_VOLUME_DOWN -> -1
            else -> return false
        }
        if (action == KeyEvent.ACTION_UP) return consumed.remove(key)
        if (action != KeyEvent.ACTION_DOWN || !visible) return false
        if (adjust(direction, repeat)) consumed.add(key)
        return key in consumed
    }
}

@Composable
private fun Root(graph: Graph, volumeLevel: Int?, volumeMuted: Boolean = false) {
    val settings by graph.settings.state.collectAsStateWithLifecycle()
    val colors = remember(settings.theme) { themeNamed(settings.theme) }
    NexusTheme(colors) {
        // The updater's questions, over whatever is on screen, only while the app is (update/).
        org.medianexus.music.ui.settings.UpdateQuestions(graph)
        val session by graph.session.state.collectAsStateWithLifecycle()
        // **What the Nexus server's machine shows** routes the screen with whether music plays:
        // signed in with no music login is a page of its own; asked to sign in again while the
        // music plays keeps the music and offers the form.
        val shown = org.medianexus.music.ui.settings.nexusShown(graph)
        var resigning by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
        androidx.compose.runtime.LaunchedEffect(shown?.screen) { if (shown?.screen != "sign_in") resigning = false }
        // H1: what becomes of a listening history the server holds, over any of these.
        org.medianexus.music.ui.held.HeldHistoryQuestion(graph, shown, formUp = resigning)
        // RECAP-A1: the yearly recap notice, once by itself, after all of those.
        org.medianexus.music.ui.settings.RecapNoticeByItself(graph, shown, formUp = resigning)
        Box(Modifier.fillMaxSize().background(Theme.colors.base).heldSeesTouch(graph.heldPlace)) {
            when (session) {
                // A moment at start-up while the saved sign-in is read: the bare background,
                // as the window had.
                SessionState.Restoring -> Unit
                SessionState.SignedOut -> {
                    val phone by graph.session.signIn.collectAsStateWithLifecycle()
                    val message = org.medianexus.music.ui.signin.signedInWithoutPlaybackMessage(shown, phone)
                    if (message != null && shown != null) {
                        org.medianexus.music.ui.signin.SignedInNoMusic(graph, shown, message)
                    } else {
                        SignInScreen(graph)
                    }
                    // Such as the settings having been found damaged, which is likely why
                    // the sign-in is being asked for.
                    Column(Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.navigationBars)) {
                        NoticeList(graph)
                    }
                }
                is SessionState.SignedIn -> if (resigning && shown?.screen == "sign_in") {
                    SignInScreen(graph, onBack = { resigning = false })
                } else {
                    Shell(graph)
                    Column(Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.statusBars)) {
                        if (shown?.screen == "sign_in") org.medianexus.music.ui.signin.SignInAgainBar(shown) { resigning = true }
                        if (shown != null) org.medianexus.music.ui.signin.NexusNotice(graph, shown)
                    }
                }
            }
            if (session !is SessionState.SignedIn || resigning && shown?.screen == "sign_in") {
                ToastHost(graph.toasts, Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.navigationBars))
            }
            if (volumeLevel != null) {
                Surface(
                    modifier = Modifier.align(Alignment.TopCenter)
                        .windowInsetsPadding(WindowInsets.statusBars).padding(top = 12.dp),
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                    color = Theme.colors.panel,
                    contentColor = Theme.colors.text,
                ) {
                    // C48: muted is said apart from a level of zero.
                    Text(if (volumeMuted) stringResource(R.string.link_volume_muted) else stringResource(R.string.link_volume_level, volumeLevel), Modifier.padding(12.dp))
                }
            }
        }
    }
}
