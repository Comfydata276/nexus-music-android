package org.medianexus.music.playback

import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlin.math.abs
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Followed host state painted on the follower card's session (decided by the bridge). */
internal data class HostFace(
    val mediaId: String, val entry: Long, val title: String, val artist: String, val album: String,
    val subtitle: String, val artworkUri: Uri?, val playing: Boolean, val buffering: Boolean,
    val controls: Boolean, val durationMs: Long, val positionMs: Long, val aim: PlayerAim.Host?,
) {
    fun sameDisplayAs(o: HostFace) = mediaId == o.mediaId && entry == o.entry && title == o.title &&
        artist == o.artist && album == o.album && subtitle == o.subtitle && artworkUri == o.artworkUri &&
        playing == o.playing && buffering == o.buffering && controls == o.controls && durationMs == o.durationMs
}

/** Plays nothing: wraps the followed host for the follower session (no ExoPlayer, no audio focus). */
@OptIn(UnstableApi::class)
internal class HostPlayer(
    looper: Looper,
    private val sendPress: (JsonElement, PlayerAim.Host) -> Unit,
) : SimpleBasePlayer(looper) {
    private var face: HostFace? = null
    private var position: PositionSupplier = PositionSupplier.ZERO

    fun update(next: HostFace) {
        val prev = face
        val est = position.get().coerceAtLeast(0L).let { if (next.durationMs > 0L) it.coerceAtMost(next.durationMs) else it }
        val drifted = prev == null || prev.playing != next.playing || prev.mediaId != next.mediaId ||
            prev.entry != next.entry || abs(next.positionMs - est) > POSITION_DRIFT_MS
        val changed = prev == null || !prev.sameDisplayAs(next) || drifted
        face = next
        if (drifted) {
            val ms = next.positionMs.coerceAtLeast(0L)
            position = if (next.playing && !next.buffering) PositionSupplier.getExtrapolating(ms, 1f) else PositionSupplier.getConstant(ms)
        }
        if (changed) invalidateState()
    }

    override fun getState(): State {
        val cur = face
        val cmds = Player.Commands.Builder()
            .addAll(Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_TIMELINE)
            .apply { if (cur?.controls == true) addAll(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) }
            .build()
        val builder = State.Builder().setAvailableCommands(cmds).setDeviceInfo(REMOTE_FIXED)
            .setPlayWhenReady(cur?.playing == true, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
            .setPlaybackState(when { cur == null -> Player.STATE_IDLE; cur.buffering -> Player.STATE_BUFFERING; else -> Player.STATE_READY })
            .setContentPositionMs(position)
        if (cur != null) {
            val meta = MediaMetadata.Builder().setTitle(cur.title).setArtist(cur.subtitle)
                .setSubtitle(cur.subtitle).setAlbumTitle(cur.album)
                .apply { cur.artworkUri?.let(::setArtworkUri); if (cur.durationMs > 0L) setDurationMs(cur.durationMs) }
                .build()
            val id = cur.mediaId.ifEmpty { "host" }
            val item = MediaItem.Builder().setMediaId(id).setMediaMetadata(meta).build()
            val data = MediaItemData.Builder(id to cur.entry).setMediaItem(item).setMediaMetadata(meta)
                .setDurationUs(if (cur.durationMs > 0L) cur.durationMs * 1_000L else C.TIME_UNSET).build()
            builder.setPlaylist(listOf(data)).setCurrentMediaItemIndex(0)
        }
        return builder.build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        face?.takeIf { it.controls }?.aim?.let { sendPress(buildJsonObject { put("play", playWhenReady) }, it) }
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val aim = face?.takeIf { it.controls }?.aim
        if (aim != null) when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> sendPress(JsonPrimitive("next"), aim)
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> sendPress(JsonPrimitive("previous"), aim)
        }
        return Futures.immediateVoidFuture()
    }

    internal companion object {
        val REMOTE_FIXED: DeviceInfo = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE).build()
        const val POSITION_DRIFT_MS = 2_000L
    }
}
