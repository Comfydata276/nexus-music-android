package org.medianexus.music.playback

import java.util.concurrent.atomic.AtomicLong

/**
 * The one order of the person's choices (M3b fixes 2, B1). Each choice of music (a list
 * played, songs queued, a car's or a spoken start) takes its place in it at the moment it is
 * made, on the phone or in the car; so do a pause, a stop, the sleep timer's pause, the sound
 * taken away, and offline mode switched on. Whatever acts later than it was asked for (a
 * lookup's result, a start being prepared, a station's rejoin, autoplay's songs) notes its
 * place when asked and acts only if nothing has taken a later one: the newest choice wins, and
 * a stop beats everything before it. The screens and the playback service run in one process
 * (the service has no `android:process`), so this is the same order for both.
 */
object Choices {
    private val last = AtomicLong()

    /** A choice takes its place: its number. It is a choice about where sound should be too. */
    fun take(): Long = last.incrementAndGet().also { where.incrementAndGet() }

    /**
     * The order of the person's choices about where sound should be (P64 second closing round,
     * rule D): one order, and every such choice advances it. Each choice [take] places does,
     * and so does each of these, which take no place in [take]'s order: an aimed control on
     * another device, Play here and "Play on this phone", choosing another device, Pause on a
     * device's row, Stop steering and signing out. A press waiting on the link whose page action
     * falls back later acts only if nothing has advanced this order since its own press. (A
     * link press takes no place in [take]'s order because a held or refused press must not
     * overtake a lookup made before it.) Every site is listed in the P64 report.
     */
    private val where = AtomicLong()

    /** A choice about where sound should be: its place in that order. */
    fun chooseWhere(): Long = where.incrementAndGet()

    /** Whether no choice about where sound should be came after `place`. */
    fun whereStands(place: Long): Boolean = where.get() == place

    /** The newest place in that order. */
    val latestWhere: Long get() = where.get()

    /** The place of the newest choice. */
    val latest: Long get() = last.get()

    /** Whether nothing has taken a place after `place`. */
    fun stands(place: Long): Boolean = last.get() == place

    /** Play or Pause tapped on the app's screens, on its way to the player, its place taken. */
    private val tapsOnTheWay = java.util.concurrent.atomic.AtomicInteger()

    /** Play or Pause tapped on the app's screens: its one place, taken now, at the tap. It
     *  takes no other when it reaches the player ([arrivedFromTap]). */
    fun tapPlayPause(): Long {
        tapsOnTheWay.incrementAndGet()
        return take()
    }

    /** Play or Pause from the app's screens has reached the player: whether it was a tap
     *  whose place was taken at the tap ([tapPlayPause]). One that wasn't takes its place now. */
    fun arrivedFromTap(): Boolean = tapsOnTheWay.getAndUpdate { if (it > 0) it - 1 else 0 } > 0
}
