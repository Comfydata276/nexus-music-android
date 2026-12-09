package org.medianexus.music.playback

// THROWAWAY spike (b1rs): never merged. Debug commands that drive the two real tokens and
// notification 1001 by hand, so the platform is the only thing under test.
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import org.medianexus.music.R

@OptIn(UnstableApi::class)
internal class Spike(
    private val service: PlaybackService, private val main: Handler, private val exo: ExoPlayer,
    private val local: MediaSession, private val openApp: () -> PendingIntent,
    private val enter: (Notification) -> Unit, private val type: () -> Int,
) {
    private var follower: MediaSession? = null
    var direct = false                  // the app's empty-queue guard lets the spike's own play stand
    private var ticking = false

    fun mark(what: String) = Log.i(TAG, "MARK $what up=${SystemClock.uptimeMillis()} svc=${System.identityHashCode(service)} type=${type()}")

    init {
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                mark("exo_state=${stateName(state)} items=${exo.mediaItemCount} pwr=${exo.playWhenReady}")
            }
            override fun onIsPlayingChanged(playing: Boolean) { mark("exo_isPlaying=$playing position=${exo.currentPosition}") }
            override fun onPlayWhenReadyChanged(pwr: Boolean, reason: Int) { mark("exo_playWhenReady=$pwr reason=$reason")
            }
        })
    }

    /** One command from `am broadcast` or the service's own start. */
    fun run(cmd: String, arg: String?) {
        mark("cmd $cmd arg=$arg")
        when (cmd) {
            // B: ordinary self-start from the live service, then immediate promotion with the host card.
            "enter" -> enterFollow(foregroundStart = false)
            "enter_fgs" -> enterFollow(foregroundStart = true)
            // A: replace 1001 in place with the local starting card, then release by mode.
            "takeover" -> takeover(arg ?: "buffer")
            // B: a simulated hand-over answered in the dark: the local card and a ready stream.
            "handover" -> takeover("ready")
            "teardown" -> { direct = false; exo.stop(); exo.clearMediaItems(); release("teardown")
                androidx.core.app.ServiceCompat.stopForeground(service, androidx.core.app.ServiceCompat.STOP_FOREGROUND_REMOVE)
                mark("stopForeground done"); service.stopSelf(); mark("stopSelf done") }
        }
    }

    private fun enterFollow(foregroundStart: Boolean) {
        val s = follower ?: MediaSession.Builder(service, HostPlayer(main.looper) { _, _ -> }.also {
            it.update(HostFace("spike-song", 1, "Spike Song", "Made-up Band", "Made-up Album", "Made-up Band on Porch",
                null, true, false, true, 180_000, 30_000, null))
        }).setId("follow").setSessionActivity(openApp()).build().also { follower = it; mark("follower token made ${it.token}") }
        val intent = Intent(service, PlaybackService::class.java).setAction(ACTION)
            .putExtra("cmd", "started").putExtra("arg", if (foregroundStart) "fgs" else "plain")
        val name = if (foregroundStart) service.startForegroundService(intent) else service.startService(intent)
        mark("self-start ${if (foregroundStart) "startForegroundService" else "startService"} -> $name")
        enter(card(s, "Spike Song", "Made-up Band on Porch"))
        mark("bridge write host card on 1001 (receipt: startForeground returned)")
    }

    private fun takeover(mode: String) {
        enter(card(local, "Starting playback", "On this phone"))
        mark("bridge write local starting card on 1001 (receipt: startForeground returned) mode=$mode")
        val url = if (mode == "ready") READY_URL else SLOW_URL
        when (mode) {
            "buffer" -> { play(url); releaseWhen("held in BUFFERING") { exo.playbackState == Player.STATE_BUFFERING && exo.playWhenReady } }
            "empty" -> { release("before any item (forced cut)"); main.postDelayed({ play(url) }, 3_000) }
            "ready" -> { play(url); releaseWhen("local playing") { exo.isPlaying } }
        }
        tick()
    }

    /** Releases the follower 2 s after the local play, once the precondition holds (checked every 100 ms). */
    private fun releaseWhen(what: String, holds: () -> Boolean) {
        val since = SystemClock.uptimeMillis()
        main.postDelayed(object : Runnable {
            override fun run() {
                if (follower == null) return
                if (holds()) release("$what: state=${stateName(exo.playbackState)} pwr=${exo.playWhenReady} playing=${exo.isPlaying}")
                else if (SystemClock.uptimeMillis() - since > 20_000) mark("PRECONDITION NOT MET ($what) state=${stateName(exo.playbackState)} pwr=${exo.playWhenReady}")
                else main.postDelayed(this, 100)
            }
        }, 2_000)
    }

    private fun play(url: String) {
        direct = true
        exo.setMediaItem(MediaItem.fromUri(url)); exo.prepare(); exo.play()
        mark("local item set and play asked url=$url")
    }

    private fun release(why: String) {
        val s = follower ?: return
        follower = null
        mark("release follower token begin ($why)"); s.release(); mark("release follower token end")
    }

    private fun tick() {
        if (ticking) return
        ticking = true
        main.post(object : Runnable {
            override fun run() {
                if (exo.mediaItemCount == 0 && follower == null && exo.playbackState == Player.STATE_IDLE) { ticking = false; return }
                mark("local position=${exo.currentPosition} state=${stateName(exo.playbackState)} playing=${exo.isPlaying}")
                main.postDelayed(this, 1_000)
            }
        })
    }

    private fun card(token: MediaSession, title: String, text: String): Notification {
        val nm = service.getSystemService(NotificationManager::class.java)
        val ch = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
        if (nm.getNotificationChannel(ch) == null) nm.createNotificationChannel(NotificationChannel(ch, "Playing", NotificationManager.IMPORTANCE_LOW))
        return NotificationCompat.Builder(service, ch).setSmallIcon(R.drawable.ic_bars).setContentTitle(title).setContentText(text)
            .setContentIntent(openApp()).setVisibility(NotificationCompat.VISIBILITY_PUBLIC).setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setStyle(MediaStyleNotificationHelper.MediaStyle(token)).build()
    }

    companion object {
        const val TAG = "B1RS"
        const val ACTION = "org.medianexus.music.SPIKE"
        const val SLOW_URL = "http://127.0.0.1:7870/slow.wav"
        const val READY_URL = "http://127.0.0.1:7870/ready.wav"
        fun stateName(s: Int) = when (s) { 1 -> "IDLE"; 2 -> "BUFFERING"; 3 -> "READY"; 4 -> "ENDED"; else -> "$s" }
    }
}
