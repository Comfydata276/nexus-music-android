package org.medianexus.music.playback

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaButtonReceiver
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.medianexus.music.Graph
import org.medianexus.music.graph
import org.medianexus.music.store.accountDirs
import org.medianexus.music.update.InstallGate

/**
 * A headset's or a car's Play button with the app not running. Media3's receiver starts the
 * playback service "in the foreground", which is a promise to the system that playback is
 * about to begin; an app that makes it and then plays nothing is killed for it. So the
 * promise is only made when there is something to resume: someone signed in, and a queue
 * saved for them. That is all a button resumes; it never goes looking for something to play.
 */
@OptIn(UnstableApi::class)
class PlayButtonReceiver : MediaButtonReceiver() {
    override fun shouldStartForegroundService(context: Context, intent: Intent): Boolean {
        val gate = InstallGate.app
        val play = gate.playAsked()
        var passedOn = false
        try {
            if (!worthStarting(context)) return false
            val marker = UUID.randomUUID().toString()
            waiting[marker] = play
            Handler(Looper.getMainLooper()).postDelayed({
                waiting.remove(marker)
                gate.playPending()
            }, InstallGate.PLAY_HELD_MS)
            intent.putExtra(PLAY, marker)
            passedOn = true
            return true
        } finally {
            if (!passedOn) gate.playSettled(play)
        }
    }

    private fun worthStarting(context: Context): Boolean {
        val settings = try {
            context.graph.settings.value
        } catch (_: UninitializedPropertyAccessException) {
            // If the graph is still starting, the service checks whether there is a queue.
            return true
        }
        val dirs = accountDirs(context.filesDir, context.cacheDir, settings.folder.ifEmpty { "-" })
        val worth = Resumption.possible(settings.folder, Graph.signInFile(context), QueueFiles.queueFile(dirs.data))
        context.graph.recording.diagnostics.note(
            if (worth) org.medianexus.music.nexus.DiagnosticNote.MEDIA_BUTTON_STARTED
            else org.medianexus.music.nexus.DiagnosticNote.MEDIA_BUTTON_EMPTY,
        )
        context.graph.diagnostics.note("a media button with the player not running: ${if (worth) "starting it" else "nothing to resume, so not started"}", now = true)
        context.graph.carLog.cause("a media button")
        if (org.medianexus.music.BuildConfig.DEBUG) android.util.Log.d("NexusPlayback", "play button with the app not running: ${if (worth) "starting the player" else "nothing to resume, not started"}")
        return worth
    }

    /** Android would not let the player be started from here. Media3 catches it; it is
     *  noted, for Settings' Diagnostics, and nothing is started. */
    override fun onForegroundServiceStartNotAllowedException(context: Context, intent: Intent, e: android.app.ForegroundServiceStartNotAllowedException) {
        takePlay(intent)?.let(InstallGate.app::playSettled)
        runCatching { context.graph.recording.diagnostics.note(org.medianexus.music.nexus.DiagnosticNote.MEDIA_BUTTON_REFUSED) }
        runCatching { context.graph.diagnostics.note("a media button with the player not running: Android would not let it be started from the background", now = true) }
    }

    internal companion object {
        private const val PLAY = "org.medianexus.music.playback.COLD_PLAY"
        private val waiting = ConcurrentHashMap<String, Long>()

        fun takePlay(intent: Intent): Long? = intent.getStringExtra(PLAY)?.let(waiting::remove)
    }
}

/** Whether "play" with nothing loaded has anything to pick up, from what is on disk alone. */
object Resumption {
    /**
     * Someone is signed in (a person's folder named in the settings, and what sign-in left
     * kept beside it), and a queue was saved for them. A few looks at the file system, quick enough for the main
     * thread in a broadcast receiver. It can be wrong in the other direction only (a queue
     * file that turns out to be damaged), and the service ends cleanly when it is.
     */
    fun possible(folder: String, signIn: File, queue: File): Boolean =
        folder.isNotEmpty() && signIn.isFile && signIn.length() > 0 && queue.isFile && queue.length() > 2
}
