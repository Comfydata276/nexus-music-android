package org.medianexus.music.playback

import kotlinx.serialization.json.JsonObject

/** A follower-card decision stamped with the [FollowFence] epoch sampled before its turn ran. */
internal data class StampedCard(val epoch: Long, val card: JsonObject)

/** Pure fence (P71 M3): blocks stale decisions after car connect, sign-out, Offline, task swipe, or shut. */
internal class FollowFence {
    @Volatile var onCut: () -> Unit = {}
    private var epoch = 0L
    private var carBlocked = false
    private var carBlockedAtRead = -1
    private var taskClosing = false

    @Synchronized fun sample(carConnected: Boolean, answerReads: Int): Long {
        if (carConnected) { carBlocked = true; carBlockedAtRead = answerReads }
        else if (carBlocked && answerReads > carBlockedAtRead) carBlocked = false
        return epoch
    }

    fun carConnected(answerReads: Int): Long =
        synchronized(this) { carBlocked = true; carBlockedAtRead = answerReads; ++epoch }.also { onCut() }

    fun carReading(connected: Boolean, answerReads: Int): Long {
        var cut = false
        val now = synchronized(this) {
            if (connected) { carBlocked = true; carBlockedAtRead = answerReads; cut = true; ++epoch }
            else { if (carBlocked && answerReads > carBlockedAtRead) carBlocked = false; epoch }
        }
        if (cut) onCut()
        return now
    }

    fun cut(): Long = synchronized(this) { ++epoch }.also { onCut() }
    fun taskRemoved(): Long = synchronized(this) { taskClosing = true; ++epoch }.also { onCut() }
    @Synchronized fun appOpened() { taskClosing = false }
    @Synchronized fun allowsHold(turnEpoch: Long, carConnected: Boolean, permitted: Boolean = true): Boolean =
        permitted && !taskClosing && !carBlocked && !carConnected && turnEpoch == epoch
}
