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
    private var gen = 0                   // step 0c: one generation per face swap; actions carry it
    private var pending = false           // a held local lookup is under way
    private var curPlay: PendingIntent? = null; private var curDel: PendingIntent? = null
    private var oldPlay: PendingIntent? = null; private var oldDel: PendingIntent? = null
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
            "takeover" -> { write(LOCAL, notice("Starting playback"), "token-free starting notice (H)"); cleanup(LOCAL)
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
            // Step 0c, the combined shape: 1002 = the PC's media card while playing, 1003 = token-free "on PC" while paused.
            "fenter" -> { selfStart(); if (arg?.contains("paused") == true) toPaused("entry paused") else toCard("entry playing") }
            "fpause" -> toPaused("PC paused")
            "fresume" -> toCard("PC resumed")
            // F4: ten pause/resume pairs, `arg` ms apart (0 = each on its own main-loop turn, back to back).
            "flap" -> { val d = arg?.toLongOrNull() ?: 0L
                for (i in 0 until 20) main.postDelayed({ if (i % 2 == 0) toPaused("flap ${i / 2 + 1}") else toCard("flap ${i / 2 + 1}") }, d * i) }
            // F5 local start pending: token-free 1001 first, the follower released, lookup held 15 s.
            "handheld" -> { write(LOCAL, notice("Starting playback"), "token-free starting notice (hand-over, lookup held)")
                release("hand-over, 1001 current"); cleanup(LOCAL); cardWhenPlaying = true; heldStart() }
            // F5: a car connect's forced cut. 1001 token-free first, follower released before admission, leftovers cancelled;
            // the car's local request (or the one already pending) plays.
            "car" -> { if (fgId != LOCAL) write(LOCAL, notice("Starting playback"), "token-free 1001 (car)")
                release("car, before admission"); cleanup(LOCAL); mark("car admitted")
                if (!pending && !exo.isPlaying) { cardWhenPlaying = true; heldStart() } else mark("car: the pending local start stands") }
            // F6: actions and delete intents carry their generation; old ones are fired late by hand.
            "fireold" -> { val p = if (arg == "del") oldDel else oldPlay; mark("firing the old ${arg ?: "play"} intent"); p?.send() ?: mark("no old intent") }
            "act" -> { val what = arg?.substringBefore(" "); val g = arg?.substringAfter("gen=")?.toIntOrNull()
                if (g != gen) mark("ACTION $what gen=$g landed: stale (current gen=$gen fgid=$fgId), ignored")
                else { mark("ACTION $what gen=$g landed: current (fgid=$fgId)"); if (what == "play" && fgId == PAUSED) toCard("Play pressed") } }
            "teardown" -> { gen++; nm.cancel(PAUSED); cardWhenPlaying = false; releaseWhenPlaying = false; direct = false; exo.pause(); exo.stop()
                // The designer's end order: foreground removed first, then the follower released, then owned rows cancelled.
                ServiceCompat.stopForeground(service, ServiceCompat.STOP_FOREGROUND_REMOVE); release("teardown"); nm.cancel(LOCAL); nm.cancel(FOLLOW)
                mark("stopForeground + cancels done"); service.stopSelf(); mark("stopSelf done") }
        }
    }

    private fun heldStart() { pending = true; mark("local lookup held ${HOLD_MS} ms")
        main.postDelayed({ pending = false; mark("local lookup let go"); startLocal(false) }, HOLD_MS) }

    private fun toPaused(why: String) {
        if (fgId == PAUSED) { mark("repeat pause ignored ($why)"); return }
        gen++; oldPlay = curPlay; oldDel = curDel; curPlay = act("play"); curDel = act("del")
        val n = noticeB("PC song · On Porch").addAction(0, "Play", curPlay).addAction(0, "Next", act("next")).setDeleteIntent(curDel).build()
        if (!write(PAUSED, n, "token-free on-PC notice gen=$gen ($why)")) return
        release("paused, 1003 current"); cleanup(PAUSED)
    }

    private fun toCard(why: String) {
        if (fgId == FOLLOW && follower != null) { mark("repeat resume ignored ($why)"); return }
        gen++
        val s = follower(playing = true)
        if (!write(FOLLOW, card(s, "PC song", "Made-up Band on Porch"), "PC media card gen=$gen ($why)")) { release("refused write, unused token"); return }
        cleanup(FOLLOW)
    }

    private fun cleanup(keep: Int) { for (id in intArrayOf(LOCAL, FOLLOW, PAUSED)) if (id != keep && posted(id)) { nm.cancel(id); mark("cancel leftover $id") } }

    private fun act(what: String): PendingIntent = PendingIntent.getBroadcast(service, gen * 4 + listOf("play", "del", "next").indexOf(what),
        Intent(ACTION).setPackage(service.packageName).putExtra("cmd", "act").putExtra("arg", "$what gen=$gen"),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun selfStart() {
        val name = service.startService(Intent(service, PlaybackService::class.java).setAction(ACTION).putExtra("arg", "plain"))
        mark("self-start startService -> $name")
    }

    private fun write(id: Int, n: Notification, what: String): Boolean = try {
        ServiceCompat.startForeground(service, id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        fgId = id
        mark("startForeground id=$id $what returned"); true
    } catch (e: Exception) { mark("startForeground id=$id $what REFUSED: $e"); false }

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

    private fun notice(text: String): Notification = noticeB(text).build()
    private fun noticeB(text: String) = NotificationCompat.Builder(service, channel()).setSmallIcon(R.drawable.ic_bars)
        .setContentTitle("Nexus Music").setContentText(text).setContentIntent(openApp()).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .setOnlyAlertOnce(true).setOngoing(true).setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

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
        const val PAUSED = 1003
        const val HOLD_MS = 15_000L
        fun stateName(s: Int) = when (s) { 1 -> "IDLE"; 2 -> "BUFFERING"; 3 -> "READY"; 4 -> "ENDED"; else -> "$s" }
    }
}
