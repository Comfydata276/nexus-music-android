package org.medianexus.music.playback

// THROWAWAY spike (b1s): never merged. The smaller "Following my PC" candidate of
// nexus-b1r-spec.md ("Disposition after the second read"), put up only to walk it on Android:
// one non-exported, start-only service of its own. It never writes, cancels, binds, takes a
// grant from or waits for PlaybackService or its notification 1001.
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.medianexus.music.BuildConfig
import org.medianexus.music.Graph
import org.medianexus.music.R
import org.medianexus.music.graph
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.ui.link.HostUi
import org.medianexus.music.ui.player.paintedPlayer

/** What the follower reads: one followed PC, what it plays, and the read-only inhibitors. */
internal data class FollowIn(
    val pc: String?, val pcName: String, val there: Boolean, val playing: Boolean,
    val title: String, val artist: String, val durationMs: Long, val positionMs: Long,
    val visible: Boolean, val blocked: String?,
) {
    /** The pure decision: off (null), following-playing (true), following-paused (false). */
    fun decide(episode: String?): Boolean? = when {
        pc == null || blocked != null -> null
        episode != null && episode != pc -> null
        else -> playing
    }

    fun shown() = "pc=$pcName(${pc?.take(12)}) there=$there playing=$playing song='$title' visible=$visible blocked=$blocked"
}

@OptIn(UnstableApi::class)
internal class FollowerService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var job: Job? = null
    private var session: MediaSession? = null
    private var player: PcPlayer? = null
    private var pc: String? = null
    private var face: Boolean? = null
    private var rev = 0
    private var foreground = false
    private var ended = false
    private var last: FollowIn? = null
    private val nm get() = getSystemService(NotificationManager::class.java)
    private val graph: Graph get() = applicationContext.graph

    private fun mark(what: String) = Log.i(TAG, "MARK $what up=${SystemClock.uptimeMillis()} svc=${System.identityHashCode(this)} fg=$foreground face=$face rev=$rev")

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        life = this
        starting = false
        mark("service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        mark("onStartCommand startId=$startId action=$action")
        if (action != null) {
            press(action, intent.getIntExtra("rev", -1))
            if (!foreground && !ended) end("an action reached a life that never entered")
            return START_NOT_STICKY
        }
        if (foreground || ended) return START_NOT_STICKY
        val now = inputs(graph)?.let { latest[0] }
        if (now == null || now.decide(null) == null || !now.visible || !now.there) {
            end("entry refused: ${now?.shown()}")
            return START_NOT_STICKY
        }
        pc = now.pc
        try {
            ServiceCompat.startForeground(this, ROW, row(now, paused = !now.playing), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            foreground = true
            mark("startForeground id=$ROW returned (plain row, no token) for ${now.pcName}")
        } catch (e: Exception) {
            mark("startForeground id=$ROW REFUSED: $e")
            end("foreground refused")
            return START_NOT_STICKY
        }
        graph.liveUseState?.setHolding(true)
        mark("link hold on")
        // SPIKE b2s (1): a plain start of the player's service, so that it (and its LinkSide)
        // outlives the activity's unbind while following. Never a bind, a stop or a foreground.
        if (BuildConfig.B2S_DARK_START) runCatching { startService(Intent(this, PlaybackService::class.java)) }
            .onSuccess { mark("B2S startService(PlaybackService) -> $it") }.onFailure { mark("B2S startService(PlaybackService) REFUSED: $it") }
        val flow = inputs(graph) ?: return START_NOT_STICKY.also { end("no link") }
        job = graph.scope.launch(Dispatchers.Main) { flow.collect(::apply) }
        return START_NOT_STICKY
    }

    private fun apply(i: FollowIn) {
        if (ended) return
        if (last?.copy(positionMs = 0) != i.copy(positionMs = 0)) mark("in ${i.shown()}")
        last = i
        if (BuildConfig.B2S_DARK_START && carry != 0 && !carried(i)) return // SPIKE b2s
        val want = i.decide(pc)
        if (want == null) {
            return end(i.blocked ?: if (i.pc == null) "no longer following a PC" else "another PC")
        }
        try {
            if (want != face) swap(want, i) else if (want) player?.update(i)
        } catch (e: Exception) {
            mark("write failed: $e")
            end("write failed")
        }
    }

    // SPIKE b2s (4): after a hand-over taken in the dark this service keeps ONLY its foreground
    // (a plain row; no card, session or control). It was entered with the app on screen, so it
    // alone gives the process Android 17's right to the sound; the player's own foreground,
    // entered from the dark, does not, and is muted within seconds. 0 no, 1 asked, 2 the phone has it.
    private var carry = 0
    private val unanswered = Runnable { if (!ended && carry == 1) { carry = 0; mark("B2S carry: no hand-over came of it"); last?.let(::apply) } }
    private val playerGone = object : Runnable {
        override fun run() {
            if (ended || carry != 2) return
            // Android 17 takes a PAUSED player's foreground once its session has been quiet for 10
            // minutes, so the card alone is the sign: while it is up, this row carries the wait.
            if (posted(1001)) main.postDelayed(this, 10_000) else end("B2S carry: the player's card is gone")
        }
    }

    /** True: go on and decide as a follower. */
    private fun carried(i: FollowIn): Boolean {
        if (i.blocked == "signed out" || i.blocked == "Offline on") return true
        val here = i.blocked == "this phone plays" || i.pc == null
        if (carry == 1) {
            if (!here) return false
            carry = 2
            main.removeCallbacks(unanswered)
            nm.notify(ROW, base().setOngoing(true).setContentTitle("Playing on this phone").setContentText("Handed over by ${last?.pcName.orEmpty().ifEmpty { "your PC" }}").build())
            mark("B2S carry: the phone has the music; plain row only")
            main.postDelayed(playerGone, 10_000)
            return false
        }
        if (i.pc == pc && i.blocked == null) {
            carry = 0
            mark("B2S carry over: following again")
            return true
        }
        return i.pc != null && i.pc != pc
    }

    private fun swap(playing: Boolean, i: FollowIn) {
        rev++
        if (playing) {
            nm.notify(ROW, row(i, paused = false))
            val s = session ?: newSession()
            player?.update(i)
            nm.notify(CARD, card(i, s))
            mark("PC playing: row without actions, media card $CARD posted")
        } else {
            // The old controls go first; the plain row already holds the foreground.
            nm.cancel(CARD)
            releaseSession("PC paused")
            nm.notify(ROW, row(i, paused = true))
            mark("PC paused: card $CARD cancelled, row with Play and Next")
            main.postDelayed({ if (!ended && face == false && posted(CARD)) { nm.cancel(CARD); mark("cancel leftover $CARD") } }, 500)
        }
        face = playing
    }

    private fun press(action: String, at: Int) {
        if (ended || !foreground || at != rev || (action == PLAY && face != false)) {
            mark("ACTION $action rev=$at stale (current rev=$rev face=$face), dropped")
            return
        }
        mark("ACTION $action rev=$at current")
        send(if (action == PLAY) PhoneLink.press("play", JsonPrimitive(true)) else JsonPrimitive("next"), "row $action")
    }

    /** The same press the app's own player sends, aimed at the player shown now; else dropped. */
    private fun send(press: JsonElement, what: String) {
        val link = graph.phoneLink
        val host = link?.host?.value
        val snap = link?.state?.value
        val aim = paintedPlayer(UpNext(), host, snap, snap?.remote?.takeUnless { snap.previewSong != null })
        if (ended || link == null || aim !is PlayerAim.Host || host?.transportDevice?.toString() != pc) {
            mark("press $what dropped (aim $aim)")
            return
        }
        mark("press $what sent=${link.control(press, aim)} to ${host?.hostName}")
    }

    private fun end(why: String) {
        if (ended) return
        ended = true
        rev++
        job?.cancel()
        mark("END $why")
        val g = graph
        if (foreground) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        foreground = false
        nm.cancel(CARD)
        releaseSession("end")
        nm.cancel(ROW)
        g.liveUseState?.setHolding(false)
        mark("link hold off; rows cancelled")
        if (life === this) life = null
        starting = false
        fresh = g.liveUseState?.current?.foreground != true
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        mark("task removed")
        end("the app was swiped away")
    }

    override fun onDestroy() {
        end("destroyed")
        mark("onDestroy")
        super.onDestroy()
    }

    private fun posted(id: Int) = nm.activeNotifications.any { it.id == id }

    private fun newSession(): MediaSession {
        val p = PcPlayer(mainLooper) { press, what -> send(press, "card $what") }
        player = p
        return MediaSession.Builder(this, p).setId(SESSION).setPeriodicPositionUpdateEnabled(false).setSessionActivity(openApp())
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                    val ok = controller.uid == Process.myUid() || controller.packageName == SYSTEM_UI
                    mark("card session connect ${controller.packageName} uid=${controller.uid} -> ${if (ok) "accepted" else "refused"}")
                    return if (ok) MediaSession.ConnectionResult.AcceptedResultBuilder(session).build() else MediaSession.ConnectionResult.reject()
                }

                override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
                    mark("card session media button from ${controllerInfo.packageName}: swallowed (no key forwarding)")
                    return true
                }
            }).build().also { session = it; mark("card session made") }
    }

    private fun releaseSession(why: String) {
        val s = session ?: return
        session = null
        player = null
        s.release()
        mark("card session released ($why)")
    }

    private fun channel(): String {
        if (nm.getNotificationChannel(CHANNEL) == null) nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Following my PC", NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null); enableVibration(false); setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            })
        return CHANNEL
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(this, 0,
        packageManager.getLaunchIntentForPackage(packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun act(action: String): PendingIntent = PendingIntent.getService(this, rev * 2 + if (action == PLAY) 0 else 1,
        Intent(this, FollowerService::class.java).setAction(action).putExtra("rev", rev),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun base(): NotificationCompat.Builder = NotificationCompat.Builder(this, channel()).setSmallIcon(R.drawable.ic_bars)
        .setContentIntent(openApp()).setVisibility(NotificationCompat.VISIBILITY_PUBLIC).setOnlyAlertOnce(true)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

    private fun row(i: FollowIn, paused: Boolean): Notification = base().setOngoing(true)
        .setContentTitle("Following ${i.pcName}")
        .setContentText(if (paused) "${i.title} · paused" else "${i.title} · ${i.artist}")
        .apply { if (paused) addAction(0, "Play", act(PLAY)).addAction(0, "Next", act(NEXT)) }
        .build()

    private fun card(i: FollowIn, s: MediaSession): Notification = base()
        .setContentTitle(i.title).setContentText("${i.artist} on ${i.pcName}")
        .setStyle(MediaStyleNotificationHelper.MediaStyle(s)).build()

    /** Plays nothing: the followed PC painted on the follower's own card. */
    private class PcPlayer(looper: Looper, private val sendPress: (JsonElement, String) -> Unit) : SimpleBasePlayer(looper) {
        private var face: FollowIn? = null

        fun update(next: FollowIn) {
            val prev = face
            face = next
            if (prev == null || prev.title != next.title || prev.playing != next.playing || prev.durationMs != next.durationMs ||
                kotlin.math.abs(prev.positionMs - next.positionMs) > 2_000) invalidateState()
        }

        override fun getState(): State {
            val cur = face
            val commands = Player.Commands.Builder().addAll(Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA,
                Player.COMMAND_GET_TIMELINE, Player.COMMAND_PLAY_PAUSE, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_NEXT).build()
            val b = State.Builder().setAvailableCommands(commands).setDeviceInfo(REMOTE_FIXED)
                .setPlayWhenReady(cur?.playing == true, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
                .setPlaybackState(if (cur == null) Player.STATE_IDLE else Player.STATE_READY)
            if (cur != null) {
                val ms = cur.positionMs.coerceAtLeast(0)
                b.setContentPositionMs(if (cur.playing) PositionSupplier.getExtrapolating(ms, 1f) else PositionSupplier.getConstant(ms))
                val meta = MediaMetadata.Builder().setTitle(cur.title).setArtist("${cur.artist} on ${cur.pcName}").setAlbumTitle(cur.pcName)
                    .apply { if (cur.durationMs > 0) setDurationMs(cur.durationMs) }.build()
                val item = MediaItem.Builder().setMediaId("pc").setMediaMetadata(meta).build()
                b.setPlaylist(listOf(MediaItemData.Builder("pc").setMediaItem(item).setMediaMetadata(meta)
                    .setDurationUs(if (cur.durationMs > 0) cur.durationMs * 1_000 else C.TIME_UNSET).build())).setCurrentMediaItemIndex(0)
            }
            return b.build()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            sendPress(PhoneLink.press("play", JsonPrimitive(playWhenReady)), if (playWhenReady) "play" else "pause")
            return Futures.immediateVoidFuture()
        }

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
            if (seekCommand == Player.COMMAND_SEEK_TO_NEXT || seekCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) sendPress(JsonPrimitive("next"), "next")
            return Futures.immediateVoidFuture()
        }
    }

    companion object {
        const val TAG = "B1S"
        const val ROW = 1101
        const val CARD = 1102
        const val CHANNEL = "b1s-following"
        const val SESSION = "b1s-follow"
        const val PLAY = "org.medianexus.music.b1s.PLAY"
        const val NEXT = "org.medianexus.music.b1s.NEXT"
        const val SYSTEM_UI = "com.android.systemui"
        val REMOTE_FIXED: DeviceInfo = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE).build()

        @Volatile private var life: FollowerService? = null

        /** SPIKE b2s: read-only, for the player's start rule: a live follow of exactly this PC. */
        fun follows(host: String?): Boolean = life?.let { it.foreground && !it.ended && it.pc != null && (it.pc == host || it.carry == 2) } == true
        /** SPIKE b2s: the remote card and its session go now (main thread), before the player's own
         *  session turns active; the follow itself (row, hold) stays until "this phone plays" ends it. */
        fun dropCard(why: String) {
            life?.takeIf { !it.ended }?.let { it.nm.cancel(CARD); it.releaseSession("B2S $why"); it.face = null; it.carry = 1
                it.main.removeCallbacks(it.unanswered); it.main.postDelayed(it.unanswered, 5_000); it.mark("B2S card dropped: $why") }
        }
        @Volatile private var starting = false
        /** A life ended while the app was on screen: the next entry needs a fresh visible visit. */
        @Volatile private var fresh = true
        private val latest = arrayOfNulls<FollowIn>(1)
        private var flow: Flow<FollowIn>? = null

        private fun watchMark(what: String) = Log.i(TAG, "MARK watch: $what up=${SystemClock.uptimeMillis()}")

        /** The inputs, read from the link and the app's own observations; never written here. */
        fun inputs(g: Graph): Flow<FollowIn>? = flow ?: run {
            val link = g.phoneLink ?: return null
            val use = g.liveUseState ?: return null
            val who = combine(g.settings.state, g.accounts.state) { s, a -> (a != null) to s.offline }
            combine(link.host, link.state, use.snapshots, g.car.state, who) { host, snap, u, car, (signedIn, offline) ->
                val there = host?.shown == HostUi.Shown.THERE
                val following = there || host?.shown == HostUi.Shown.HELD
                val remote = snap?.remote?.takeIf { snap.previewSong == null }
                val song = snap?.previewSong ?: remote?.song
                FollowIn(
                    pc = host?.transportDevice?.toString()?.takeIf { following }, pcName = host?.hostName.orEmpty(), there = there,
                    playing = snap?.shownPlaying ?: if (snap?.previewSong != null) snap.previewPlaying else remote?.playButtonShowsPause == true,
                    title = song?.title.orEmpty(), artist = song?.artistLabel.orEmpty(),
                    durationMs = remote?.durationMs ?: 0L, positionMs = remote?.positionMs ?: 0L, visible = u.foreground,
                    blocked = when {
                        !signedIn -> "signed out"
                        offline -> "Offline on"
                        u.playing -> "this phone plays"
                        car.connected -> "a car is connected"
                        else -> null
                    },
                ).also { latest[0] = it }
            }.also { flow = it }
        }

        /** Enters only from a visible follow of one PC; never from the dark. */
        fun watch(g: Graph, context: Context) {
            if (!BuildConfig.B1S_FOLLOWER || !BuildConfig.NEXUS_ONE_HOST) return
            val inputs = inputs(g) ?: return
            g.scope.launch(Dispatchers.Main) {
                inputs.collect { i ->
                    if (!i.visible) fresh = true
                    if (life == null && !starting && fresh && i.visible && i.there && i.decide(null) != null) {
                        starting = true
                        fresh = false
                        watchMark("visible follow of ${i.pcName}: starting the follower (${i.shown()})")
                        runCatching { context.startService(Intent(context, FollowerService::class.java)) }
                            .onFailure { starting = false; watchMark("startService REFUSED: $it") }
                    }
                }
            }
        }
    }
}
