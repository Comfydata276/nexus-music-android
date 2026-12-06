package org.medianexus.music.playback

import org.medianexus.music.net.Song
import org.medianexus.music.nexus.DiagnosticFault
import org.medianexus.music.nexus.EventId
import org.medianexus.music.nexus.JournalScope
import org.medianexus.music.nexus.Listening
import org.medianexus.music.nexus.PlayBegan
import org.medianexus.music.nexus.PlayOrigin
import org.medianexus.music.nexus.PlaySound
import org.medianexus.music.nexus.StopReason
import org.medianexus.music.nexus.RecapStartFacts

/** Only the player's application thread touches this. Its sink only offers records. */
internal class ListeningPlayback(
    private val clock: () -> Long,
    private val recaps: (JournalScope) -> Boolean = { false },
    private val record: (Listening, JournalScope) -> EventId?,
) {
    private data class Play(
        val id: EventId,
        val scope: JournalScope,
        val entry: Long,
        var duration: Long?,
        var played: Long,
        var runningSince: Long?,
        var lastPosition: Long,
        var paused: Boolean = false,
        var restored: Boolean = false,
    )

    private var play: Play? = null
    private var checkedAt = 0L

    /** Only the locally restored occurrence may continue the durable Start. */
    fun restore(scope: JournalScope, entry: Long, id: EventId, position: Long) {
        if (play != null) return
        play = Play(id, scope, entry, null, 0, null, position, paused = true, restored = true)
    }

    /** The queue still resumes the same Start. Close this audible interval
     *  now when Android gives us a service shutdown turn. */
    fun endService(entry: Long?, position: Long) {
        val current = play ?: return
        if (recaps(current.scope) && !current.restored && current.entry == entry) {
            stop(entry, position, StopReason.UNKNOWN)
        }
    }

    /** Ending the service is a pause in this play. The next service reads the journal. */
    fun detach() {
        play = null
    }

    fun sounding(
        scope: JournalScope,
        entry: Long,
        song: Song,
        from: PlayOrigin,
        began: PlayBegan,
        sound: PlaySound,
        position: Long,
        duration: Long?,
        evidenceEntry: Long?,
        recap: () -> RecapStartFacts? = { null },
    ) {
        if (evidenceEntry != entry) return
        val existing = play
        if (existing?.entry == entry && existing.scope == scope) {
            if (existing.restored) {
                existing.duration = duration
                existing.restored = false
                checkedAt = -CHECKPOINT_MILLIS
            }
            resume(entry, position)
            running(true)
            return
        }
        // Confirmed audio for a new entry supersedes a dormant continuation, even if
        // recording its Start fails. A sounding play whose Stop was missed is closed here.
        if (existing?.restored == true) play = null
        else if (existing != null) stop(existing.entry, existing.lastPosition, StopReason.UNKNOWN)
        val id = record(Listening.Start(song, from, began, sound, position, recap()), scope) ?: return
        play = Play(id, scope, entry, duration, 0, clock(), position)
        // Keep the first tick eligible so even a short play has a recovery position.
        checkedAt = -CHECKPOINT_MILLIS
    }

    fun running(on: Boolean) {
        val current = play?.takeUnless { it.restored || (on && it.paused) } ?: return
        val at = clock()
        if (on) {
            if (current.runningSince == null) current.runningSince = at
        } else {
            current.runningSince?.let { current.played += (at - it).coerceAtLeast(0) }
            current.runningSince = null
        }
    }

    fun resumeAlreadySounded(entry: Long?, position: Long) {
        if (play?.restored == false) resume(entry, position)
    }

    private fun resume(entry: Long?, position: Long) {
        val current = play?.takeIf { it.entry == entry && it.paused } ?: return
        current.paused = false
        current.lastPosition = position
        record(Listening.Resume(current.id, position), current.scope)
        if (recaps(current.scope)) checkpoint(entry, position, force = true)
    }

    fun pause(entry: Long?, position: Long) {
        val current = play?.takeIf { it.entry == entry && !it.paused } ?: return
        running(false)
        current.paused = true
        record(Listening.Pause(current.id, position), current.scope)
        checkpoint(entry, position, force = true)
    }

    fun seek(entry: Long?, from: Long, to: Long) {
        val current = play?.takeIf { it.entry == entry && !it.restored } ?: return
        if (from == to) return
        record(Listening.Seek(current.id, from, to), current.scope)
        checkpoint(entry, to, force = true)
    }

    fun stop(entry: Long?, position: Long, reason: StopReason, fault: DiagnosticFault? = null) {
        val current = play?.takeIf { it.entry == entry } ?: return
        if (current.restored && reason != StopReason.STOPPED) return
        running(false)
        play = null
        record(Listening.Stop(current.id, position, current.duration, current.played, reason, fault), current.scope)
    }

    fun retire(scope: JournalScope?, entry: Long?, position: Long) {
        val existing = play ?: return
        if (existing.scope == scope) return
        if (existing.restored) play = null
        else if (existing.entry == entry) stop(entry, position, StopReason.STOPPED)
        else stop(existing.entry, existing.lastPosition, StopReason.UNKNOWN)
    }

    fun checkpoint(entry: Long?, position: Long, force: Boolean = false) {
        val current = play?.takeIf { it.entry == entry && !it.restored } ?: return
        val at = clock()
        val recap = recaps(current.scope)
        val interval = if (recap) 2_000L else CHECKPOINT_MILLIS
        if (!force && at - checkedAt < interval) return
        checkedAt = at
        current.lastPosition = position
        val heard = if (recap) current.played + (current.runningSince?.let { (at - it).coerceAtLeast(0) } ?: 0) else null
        record(Listening.Position(current.id, position, heard), current.scope)
    }

    companion object {
        private const val CHECKPOINT_MILLIS = 10_000L
    }
}
