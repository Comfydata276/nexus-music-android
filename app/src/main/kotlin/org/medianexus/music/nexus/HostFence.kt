package org.medianexus.music.nexus

/**
 * One-host mode's fence for the saved-queue writer (the lead's ruling on retiring; design D2
 * 4.4), in memory for this run of the app. When the word stops this phone's activation, the
 * link retires it here, on its turn, before the player is stopped; the shared queue's
 * reservation and its checked send then refuse a save whose local choice was made before that
 * retirement. A newer local press saves normally. Every writer of the saved queue asks it at
 * its last check before sending: the shared queue (NexusQueue, by the choice it saves) and the
 * music server's saved queue (QueueStep, by [open]). Nothing here touches the disk, and in
 * steer mode nothing is ever retired, so every save is allowed as before.
 */
internal object HostFence {
    private val lock = Any()
    private var retirements = 0L
    private var lifted = 0L
    private val retired = ArrayDeque<Long>()

    /** What a local choice is made under: the retirements so far. */
    fun mark(): Long = synchronized(lock) { retirements }

    /** The word stopped this activation (core's `host_retired`). */
    fun retire(act: Long) = synchronized(lock) {
        retirements++
        retired.addLast(act)
        if (retired.size > KEPT) retired.removeFirst()
    }

    /** A newer choice here (a press, or a command's claim of the queue): saves are allowed again. */
    fun chosen() = synchronized(lock) { lifted = retirements }

    /** A stop that stopped being due without being carried out: as if this activation had
     * never been retired, for both writers (the choices made before it save again). */
    fun unretire(act: Long) = synchronized(lock) {
        if (retired.remove(act)) retirements--
        lifted = retirements
    }

    /** No activation has been retired since the newest choice here. */
    fun open(): Boolean = synchronized(lock) { lifted == retirements }

    /** A choice made under [mark] may still save: no activation has been retired since. */
    fun allows(mark: Long): Boolean = synchronized(lock) { retirements == mark }

    /** Whether this activation was retired in this run (the last few are kept). */
    fun retired(act: Long): Boolean = synchronized(lock) { act in retired }

    private const val KEPT = 16
}

/**
 * One-host mode: the names of the signed-in account's devices as the live line's roster gave
 * them, by the account's session (the line's `account_generation`, the same number as the app
 * scope's `generation`) and the server's device number, for the queue's quiet "Last played on …"
 * row (the shared queue's offer names its device by number only). Kept after a device leaves the
 * roster (the device whose queue is offered is often the one no longer there); forgotten when
 * the account is retired (sign-out, a switch, the session ended). Empty in steer mode.
 */
internal object HostNames {
    private val names = java.util.concurrent.ConcurrentHashMap<Pair<String, Long>, String>()

    fun heard(account: String, device: Long, name: String) {
        if (name.isNotBlank()) names[account to device] = name
    }

    fun of(account: String?, device: Long?): String? =
        if (account == null || device == null) null else names[account to device]

    fun forget() = names.clear()
}
