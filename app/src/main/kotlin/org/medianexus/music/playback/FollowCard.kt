package org.medianexus.music.playback

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Process
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.*
import kotlinx.serialization.json.*
import org.medianexus.music.R
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.store.CoverProvider
import org.medianexus.music.ui.link.HostUi

/**
 * Owns the follower card's second (never-exported) media session and foreground notification.
 * When [ownsFace] is false, Media3 and [PlaybackService] run their base paths untouched.
 */
@OptIn(UnstableApi::class)
internal class FollowCard(
    private val context: Context,
    private val main: Handler,
    private val host: Host,
    private val buildSession: (HostPlayer, MediaSession.Callback) -> MediaSession = { p, cb ->
        MediaSession.Builder(context, p).setId(SESSION_ID).setPeriodicPositionUpdateEnabled(false)
            .setSessionActivity(host.openApp()).setCallback(cb).build()
    },
    private val releaseSession: (MediaSession) -> Unit = MediaSession::release,
) {
    internal interface Host {
        fun openApp(): PendingIntent
        fun artworkId(): String?
        fun sendPress(press: JsonElement, aim: PlayerAim.Host)
        fun forwardMediaKey(intent: Intent)
        fun allowCaller(controller: MediaSession.ControllerInfo): Boolean
        fun enterForeground(notification: Notification, starting: Boolean = true)
        fun leaveForeground()
        fun handToMedia3()
        fun localBusy(): Boolean
        fun allowsHold(epoch: Long): Boolean = true
        fun onHoldingChanged(holding: Boolean)
        fun onRefused(error: RuntimeException)
    }

    val ownsFace: Boolean get() = active
    private var active = false
    private var session: MediaSession? = null
    private var retired: MediaSession? = null
    private val player = HostPlayer(main.looper, host::sendPress)
    private var lastFace: HostFace? = null
    private var lastHostName = ""
    private var lastKey: Any? = null
    private var refusal: String? = null
    private var lastInput: Triple<StampedCard?, PhoneLink.Snapshot?, HostUi?> = Triple(null, null, null)

    private val clearRefusal = Runnable {
        if (refusal == null) return@Runnable
        refusal = null
        lastInput.first?.let { if (active) apply(it, lastInput.second, lastInput.third) }
    }
    private val reconcile = Runnable {
        val s = session; val f = lastFace
        if (active && s != null && f != null) runCatching { host.enterForeground(notification(s, f), starting = false) }
    }
    private val sessionCallback = object : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo) =
            if (!host.allowCaller(controller)) MediaSession.ConnectionResult.reject()
            else MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                .setAvailableSessionCommands(SessionCommands.EMPTY).setAvailablePlayerCommands(PLAYER_COMMANDS).build()
        override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent) =
            true.also { host.forwardMediaKey(intent) }
    }

    fun apply(stamped: StampedCard?, snapshot: PhoneLink.Snapshot?, ui: HostUi?) {
        lastInput = Triple(stamped, snapshot, ui)
        val card = stamped?.card
        val allowed = stamped != null && host.allowsHold(stamped.epoch)
        if (!allowed || card?.get("hold")?.jsonPrimitive?.booleanOrNull != true) {
            return exit(
                keepForeground = allowed && (card?.get("ended") as? JsonPrimitive)?.contentOrNull == "here",
                releaseNow = !allowed,
            )
        }
        val face = faceOf(card, snapshot, ui)
        if (!active) enterHold(face) else updateHold(face)
    }

    /** M1: restores the follower card in place if a failed local start stood down while the host still holds. */
    fun restoreIfHeld(): Boolean {
        val (stamped, snap, ui) = lastInput
        if (active || stamped == null || !host.allowsHold(stamped.epoch)) return false
        if (stamped.card["hold"]?.jsonPrimitive?.booleanOrNull != true) return false
        return enterHold(faceOf(stamped.card, snap, ui))
    }

    fun showRefusal(words: String, forSong: String? = null) {
        if (!active || words.isBlank()) return
        if (forSong != null && lastFace?.mediaId?.isNotEmpty() == true && lastFace?.mediaId != forSong) return
        refusal = words
        main.removeCallbacks(clearRefusal)
        main.postDelayed(clearRefusal, REFUSAL_MS)
        lastInput.first?.let { apply(it, lastInput.second, lastInput.third) }
    }

    fun ensureForegroundForStart(): Boolean {
        val s = session ?: return false; val f = lastFace ?: return false
        return active && runCatching { host.enterForeground(notification(s, f), starting = false); true }.getOrDefault(false)
    }

    /** One place sets [active] = true; any exception rolls back cleanly in finally (ruling 7). */
    private fun enterHold(face: HostFace): Boolean {
        var entered = false
        try {
            val s = session ?: retired?.also { retired = null } ?: buildSession(player, sessionCallback).also { session = it }
            session = s
            lastFace = face
            player.update(face)
            val n = notification(s, face)
            active = true
            host.enterForeground(n, starting = true)
            entered = true
            lastKey = keyOf(face)
            host.onHoldingChanged(true)
            main.removeCallbacks(reconcile); main.post(reconcile)
            return true
        } catch (e: RuntimeException) {
            host.onRefused(e); return false
        } finally {
            if (!entered) {
                active = false; lastKey = null; host.onHoldingChanged(false); releaseSessionOnly()
            }
        }
    }

    private fun updateHold(face: HostFace) {
        val s = session ?: return
        lastFace = face; player.update(face)
        val key = keyOf(face)
        if (key != lastKey) {
            lastKey = key
            runCatching { host.enterForeground(notification(s, face), starting = false) }.onFailure {
                if (it is RuntimeException) { host.onRefused(it); exit(keepForeground = false) }
            }
        }
    }

    /** One finally-style place clears [active] = false and completes handover/teardown even on throw (M1, ruling 7). */
    fun exit(keepForeground: Boolean, releaseNow: Boolean = !keepForeground) {
        val was = active
        refusal = null; main.removeCallbacks(clearRefusal); main.removeCallbacks(reconcile)
        val handOver = was && (keepForeground || host.localBusy())
        if (handOver) {
            // Defer destroying the follower token until Media3 owns notification 1001 (releaseRetired),
            // so Android 17's MediaSessionService cannot fire setFgsInactiveLocked during the swap.
            session?.let { s -> retired?.let { runCatching { releaseSession(it) } }; retired = s; session = null }
            host.handToMedia3()
        }
        try {
            if (!handOver && (releaseNow || !host.localBusy())) releaseAllSessions()
        } finally {
            active = false; lastFace = null; lastKey = null; host.onHoldingChanged(false)
            if (was && !handOver) host.leaveForeground()
        }
    }

    /** Releases a follower token parked during M1 handover once Media3 owns notification 1001. */
    fun releaseRetired() { retired?.let { retired = null; releaseSession(it) } }

    private fun releaseSessionOnly() { session?.let { session = null; releaseSession(it) } }

    private fun releaseAllSessions() {
        val err = runCatching { releaseSessionOnly() }.exceptionOrNull()
        val err2 = runCatching { releaseRetired() }.exceptionOrNull()
        (err ?: err2)?.let { throw it }
    }

    private fun faceOf(card: JsonObject, snapshot: PhoneLink.Snapshot?, ui: HostUi?): HostFace {
        val preview = snapshot?.previewSong
        val remote = snapshot?.remote?.takeIf { preview == null }
        val song = preview ?: remote?.song
        val prev = lastFace
        val hostName = ui?.hostName?.takeIf(String::isNotEmpty)?.also { lastHostName = it } ?: lastHostName
        val title = song?.title?.takeIf(String::isNotEmpty) ?: prev?.title ?: context.getString(R.string.app_name)
        val artist = song?.artistLabel ?: prev?.artist.orEmpty()
        val artwork = song?.coverArt?.takeIf(String::isNotEmpty)?.let { id -> host.artworkId()?.let { CoverProvider.uriFor(it, id) } }
            ?: if (song == null) prev?.artworkUri else null
        val playing = if (snapshot == null) prev?.playing == true
            else snapshot.shownPlaying ?: if (preview != null) snapshot.previewPlaying else remote?.playButtonShowsPause == true
        val words = snapshot?.remoteWords.orEmpty()
        val durationMs = remote?.durationMs?.takeIf { it > 0L } ?: (song?.duration?.times(1_000L) ?: prev?.durationMs ?: 0L)
        val positionMs = when { preview != null -> 0L; remote != null -> remote.positionMs; else -> prev?.positionMs ?: 0L }
        val aim = ui?.transportDevice?.let { PlayerAim.Host(it, remote?.handle, summary = snapshot?.summaryHandle?.takeIf { remote == null }) } ?: prev?.aim
        val moving = ui?.moving?.let { k -> if (k == HostUi.HERE) context.getString(R.string.link_this_phone) else (ui.playOn + listOfNotNull(ui.playingOn)).firstOrNull { it.key == k }?.name }
        val mediaId = song?.id?.takeIf(String::isNotEmpty) ?: prev?.mediaId.orEmpty()
        val entry = remote?.entry ?: prev?.entry ?: 0L
        if (refusal != null && prev != null && (mediaId != prev.mediaId || (entry != 0L && prev.entry != 0L && entry != prev.entry))) {
            refusal = null; main.removeCallbacks(clearRefusal)
        }
        val subtitle = refusal ?: when ((card["line"] as? JsonPrimitive)?.contentOrNull) {
            "reconnecting" -> context.getString(R.string.host_reconnecting)
            "away" -> if (hostName.isNotEmpty()) context.getString(R.string.card_host_away, hostName) else context.getString(R.string.host_not_here)
            "moving" -> if (!moving.isNullOrEmpty()) context.getString(R.string.host_moving, moving) else context.getString(R.string.card_moving)
            else -> when {
                artist.isNotEmpty() && hostName.isNotEmpty() -> context.getString(R.string.card_artist_on_host, artist, hostName)
                hostName.isNotEmpty() -> context.getString(R.string.card_on_host, hostName)
                else -> artist
            }
        }
        return HostFace(
            mediaId, entry, title, artist, song?.album ?: prev?.album.orEmpty(), subtitle, artwork, playing,
            words.startsWith("Starting") || words.startsWith("Buffering"),
            card["controls"]?.jsonPrimitive?.booleanOrNull == true, durationMs, positionMs, aim,
        )
    }

    private fun keyOf(f: HostFace) = listOf(f.title, f.subtitle, f.playing, f.controls, lastHostName)

    private fun notification(hostSession: MediaSession, face: HostFace): Notification {
        val nm = context.getSystemService(NotificationManager::class.java)
        val ch = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
        if (nm != null && nm.getNotificationChannel(ch) == null) {
            nm.createNotificationChannel(NotificationChannel(ch, context.getString(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_NAME_RESOURCE_ID), NotificationManager.IMPORTANCE_LOW))
        }
        return NotificationCompat.Builder(context, ch)
            .setSmallIcon(R.drawable.ic_bars).setContentTitle(face.title).setContentText(face.subtitle)
            .apply { if (lastHostName.isNotEmpty()) setSubText(context.getString(R.string.card_on_host, lastHostName)) }
            .setContentIntent(host.openApp()).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true).setOngoing(false).setGroup(DefaultMediaNotificationProvider.GROUP_KEY)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setStyle(MediaStyleNotificationHelper.MediaStyle(hostSession)).build()
    }

    internal companion object {
        const val SESSION_ID = "follow"
        const val ACTION_FOLLOW_HOLD = "org.medianexus.music.FOLLOW_HOLD"
        const val REFUSAL_MS = 10_000L
        private val BLUETOOTH = setOf("com.android.bluetooth", "com.google.android.bluetooth")
        private val CAR = setOf(CarPresence.ANDROID_AUTO, "com.google.android.autosimulator", "com.google.android.carassistant")
        val PLAYER_COMMANDS: Player.Commands = Player.Commands.Builder().addAll(
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS,
        ).build()

        fun isCallerAllowed(
            packageName: String, uid: Int, uidPackages: Collection<String>,
            isTrusted: Boolean, knownHost: Boolean, userAllowed: Boolean,
            isAndroidAuto: (String) -> Boolean = CarPresence::isAndroidAuto,
        ): Boolean {
            if ((uidPackages + packageName).any { it.isNotEmpty() && (it in BLUETOOTH || it in CAR || isAndroidAuto(it)) }) return false
            return uid == Process.myUid() || isTrusted || knownHost || userAllowed
        }
    }
}
