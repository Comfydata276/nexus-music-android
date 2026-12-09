package org.medianexus.music.playback

// THROWAWAY spike (b1rs): never merged. Debug commands that drive the two real tokens and
// the foreground notifications by hand, so the platform is the only thing under test.
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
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
    private val type: () -> Int,
    /** The real local start: a library lookup, then `player.play` (through `mayPlay`); park = load paused. */
    private val startLocal: (park: Boolean) -> Unit,
    private val pauseLocal: () -> Unit,
    /** Today's line: `holdForeground` (its token-free 1001) for a pending start. */
    private val hold: () -> Boolean,
) {
    private var follower: MediaSession? = null
    private var hostPlayer: HostPlayer? = null
    var direct = false                  // the app's empty-queue guard lets a spike-set item stand
    private var ticking = false
    private var cardWhenPlaying = false   // write the local media card on 1001 once local audio plays
    private var releaseWhenPlaying = false
    private val nm get() = service.getSystemService(NotificationManager::class.java)

    fun mark(what: String) = Log.i(TAG, "MARK $what up=${SystemClock.uptimeMillis()} svc=${System.identityHashCode(service)} type=${type()} fgid=${fgId}")
    private var fgId = 0

    init {
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                mark("exo_state=${stateName(state)} items=${exo.mediaItemCount} pwr=${exo.playWhenReady}")
            }
            override fun onIsPlayingChanged(playing: Boolean) {
                mark("exo_isPlaying=$playing position=${exo.currentPosition}")
                if (playing && cardWhenPlaying) {
                    cardWhenPlaying = false
                    write(LOCAL, card(local, "Local song", "Playing on this phone"), "local media card (W)")
                    if (releaseWhenPlaying) { releaseWhenPlaying = false; release("after the verified local write") }
                }
                if (playing) tick()
            }
            override fun onPlayWhenReadyChanged(pwr: Boolean, reason: Int) { mark("exo_playWhenReady=$pwr reason=$reason") }
        })
    }

    /** One command from `am broadcast`. */
    fun run(cmd: String, arg: String?) {
        mark("cmd $cmd arg=$arg")
        val id = if (arg?.contains("shared") == true) LOCAL else FOLLOW
        when (cmd) {
            // Follower entry: an ordinary self-start, then the follower's MediaStyle card (playing or paused) on `id`.
            "enter" -> { selfStart(); write(id, card(follower(playing = arg?.contains("paused") != true), "PC song", "Made-up Band on Porch"), "follower card") }
            // E: an ordinary token-free notice on the follower id, no follower session at all.
            "enter_plain" -> { selfStart(); write(FOLLOW, notice("Following Porch"), "plain follower notice") }
            "pcpause" -> { hostPlayer?.update(face(false)); mark("follower now paused (truthful)") }
            "park" -> startLocal(true)
            // A local song that plays (started service; the line's hold through mayPlay), its media card on 1001.
            "localplay" -> { selfStart(); cardWhenPlaying = true; startLocal(false) }
            "pauselocal" -> pauseLocal()
            // C (a)/(b): the forced cut. Token-free starting notice on 1001 first, release at once, lookup held.
            "cut" -> { write(LOCAL, notice("Starting playback"), "token-free starting notice (H/P)"); release("forced cut, at once")
                cardWhenPlaying = true; heldStart() }
            // C (c), D and E hand-over: token-free notice, start now, card when playing, then release.
            "takeover" -> { write(LOCAL, notice("Starting playback"), "token-free starting notice (H)")
                cardWhenPlaying = true; releaseWhenPlaying = follower != null; startLocal(false) }
            // C (e): the old shared-id case, the local MediaStyle starting card on 1001, release 2 s later, lookup held.
            "shared_delay" -> { write(LOCAL, card(local, "Starting playback", "On this phone"), "local MediaStyle starting card (shared id)")
                main.postDelayed({ release("2 s after the replacement write") }, 2_000); cardWhenPlaying = true; heldStart() }
            // C (d): the reverse, local playing to the PC's card back.
            "back" -> { write(FOLLOW, card(follower(playing = true), "PC song", "Made-up Band on Porch"), "follower card back")
                pauseLocal(); main.postDelayed({ if (posted(LOCAL)) { nm.cancel(LOCAL); mark("cancel 1001 (still posted)") } else mark("1001 already gone") }, 500) }
            // E controls: today's line, no follower, a pending local start held 5 s.
            // As the manager does after a pause: out of the foreground, the 1001 card left posted.
            "detach" -> { ServiceCompat.stopForeground(service, ServiceCompat.STOP_FOREGROUND_DETACH); fgId = 0; mark("stopForeground(DETACH) done (intended)") }
            "pending" -> { selfStart(); mark("holdForeground -> ${hold()}"); cardWhenPlaying = true; main.postDelayed({ startLocal(false) }, 5_000) }
            "teardown" -> { cardWhenPlaying = false; releaseWhenPlaying = false; direct = false; exo.pause(); exo.stop(); release("teardown")
                ServiceCompat.stopForeground(service, ServiceCompat.STOP_FOREGROUND_REMOVE); nm.cancel(LOCAL); nm.cancel(FOLLOW)
                mark("stopForeground + cancels done"); service.stopSelf(); mark("stopSelf done") }
        }
    }

    private fun heldStart() { mark("local lookup held ${HOLD_MS} ms"); main.postDelayed({ mark("local lookup let go"); startLocal(false) }, HOLD_MS) }

    private fun selfStart() {
        val name = service.startService(Intent(service, PlaybackService::class.java).setAction(ACTION).putExtra("arg", "plain"))
        mark("self-start startService -> $name")
    }

    private fun write(id: Int, n: Notification, what: String) {
        ServiceCompat.startForeground(service, id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        fgId = id
        mark("startForeground id=$id $what returned")
    }

    private fun posted(id: Int) = nm.activeNotifications.any { it.id == id }

    private fun face(playing: Boolean) = HostFace("spike-song", 1, "PC song", "Made-up Band", "Made-up Album", "Made-up Band on Porch",
        null, playing, false, true, 180_000, 30_000, null)

    private fun follower(playing: Boolean): MediaSession = follower ?: run {
        val p = HostPlayer(main.looper) { _, _ -> }.also { it.update(face(playing)); hostPlayer = it }
        MediaSession.Builder(service, p).setId("follow").setPeriodicPositionUpdateEnabled(false).setSessionActivity(openApp()).build()
            .also { follower = it; mark("follower token made playing=$playing") }
    }

    private fun release(why: String) {
        val s = follower ?: return
        follower = null; hostPlayer = null
        mark("release follower token begin ($why)"); s.release(); mark("release follower token end")
    }

    private fun tick() {
        if (ticking) return
        ticking = true
        main.post(object : Runnable {
            override fun run() {
                if (!exo.isPlaying) { ticking = false; return }
                mark("local position=${exo.currentPosition}")
                main.postDelayed(this, 1_000)
            }
        })
    }

    private fun channel(): String {
        val ch = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
        if (nm.getNotificationChannel(ch) == null) nm.createNotificationChannel(NotificationChannel(ch, "Playing", NotificationManager.IMPORTANCE_LOW))
        return ch
    }

    private fun notice(text: String): Notification = NotificationCompat.Builder(service, channel()).setSmallIcon(R.drawable.ic_bars)
        .setContentTitle("Nexus Music").setContentText(text).setContentIntent(openApp()).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .setOnlyAlertOnce(true).setOngoing(true).setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE).build()

    private fun card(token: MediaSession, title: String, text: String): Notification =
        NotificationCompat.Builder(service, channel()).setSmallIcon(R.drawable.ic_bars).setContentTitle(title).setContentText(text)
            .setContentIntent(openApp()).setVisibility(NotificationCompat.VISIBILITY_PUBLIC).setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setStyle(MediaStyleNotificationHelper.MediaStyle(token)).build()

    companion object {
        const val TAG = "B1RS"
        const val ACTION = "org.medianexus.music.SPIKE"
        const val LOCAL = 1001
        const val FOLLOW = 1002
        const val HOLD_MS = 15_000L
        fun stateName(s: Int) = when (s) { 1 -> "IDLE"; 2 -> "BUFFERING"; 3 -> "READY"; 4 -> "ENDED"; else -> "$s" }
    }
}
