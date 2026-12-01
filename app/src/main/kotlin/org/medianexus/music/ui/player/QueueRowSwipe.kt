package org.medianexus.music.ui.player

import kotlin.math.abs

/**
 * A queue row's sideways swipe (the owner's ask): left to right plays a copy of the song next
 * and leaves the row where it is (as swipe-to-queue does in song lists, and never from
 * Android's back edge); right to left takes the row out, as before. A drag that starts up or
 * down is the list's scroll.
 */
internal class QueueRowSwipe(start: Float, edge: Float, private val slop: Float, private val threshold: Float, private val removeAt: Float) {
    enum class Way { WAITING, NEXT, REMOVE, IGNORED }
    enum class Outcome { NONE, PLAY_NEXT, REMOVE }

    private val nearEdge = start < edge

    var way = Way.WAITING
        private set
    var distance = 0f
        private set
    val ready get() = way == Way.NEXT && distance >= threshold

    fun move(horizontal: Float, vertical: Float): Way {
        if (way == Way.WAITING) {
            way = when {
                abs(vertical) >= slop && abs(vertical) >= abs(horizontal) -> Way.IGNORED
                horizontal >= slop && horizontal >= abs(vertical) * 1.5f -> if (nearEdge) Way.IGNORED else Way.NEXT
                horizontal <= -slop && -horizontal >= abs(vertical) -> Way.REMOVE
                else -> Way.WAITING
            }
        }
        distance = when (way) {
            Way.NEXT -> horizontal.coerceAtLeast(0f)
            Way.REMOVE -> horizontal.coerceAtMost(0f)
            else -> 0f
        }
        return way
    }

    /** The gesture was taken away (the sheet dismissed, a system gesture): nothing happens,
     *  however far it had gone (review of P28, 7). */
    fun cancel() {
        way = Way.IGNORED
        distance = 0f
    }

    fun finish(): Outcome {
        val outcome = when {
            ready -> Outcome.PLAY_NEXT
            way == Way.REMOVE && distance < -removeAt -> Outcome.REMOVE
            else -> Outcome.NONE
        }
        way = Way.IGNORED
        return outcome
    }
}
