package org.medianexus.music.nexus

/**
 * One-host mode's fence for the saved-queue writer (the lead's ruling on retiring; design D2
 * 4.4), in memory for this run of the app. When the word stops this phone's activation, the
 * link retires it here, on its turn, before the player is stopped; the shared queue's
 * reservation and its checked send then refuse a save whose local choice was made before that
 * retirement. A newer local press saves normally. Nothing here touches the disk, and in steer
 * mode nothing is ever retired, so every save is allowed as before.
 */
internal object HostFence {
    private val lock = Any()
    private var retirements = 0L
    private val retired = ArrayDeque<Long>()

    /** What a local choice is made under: the retirements so far. */
    fun mark(): Long = synchronized(lock) { retirements }

    /** The word stopped this activation (core's `host_retired`). */
    fun retire(act: Long) = synchronized(lock) {
        retirements++
        retired.addLast(act)
        if (retired.size > KEPT) retired.removeFirst()
    }

    /** A choice made under [mark] may still save: no activation has been retired since. */
    fun allows(mark: Long): Boolean = synchronized(lock) { retirements == mark }

    /** Whether this activation was retired in this run (the last few are kept). */
    fun retired(act: Long): Boolean = synchronized(lock) { act in retired }

    private const val KEPT = 16
}
