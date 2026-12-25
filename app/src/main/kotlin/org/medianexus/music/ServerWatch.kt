package org.medianexus.music

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.medianexus.music.net.ApiError

/** Where the app stands with the server: offline mode switched on by hand, and whether the
 *  server could be reached when it was last asked. */
data class Reach(
    val manual: Boolean = false,
    val unreachable: Boolean = false,
    /** Whether it is known which: false only for the moment after an account is taken on,
     *  before the server has answered or failed to. Then what is on the phone is shown
     *  first, and nothing waits on the server that has an answer here (the car, started
     *  cold in a dead spot, must not sit waiting to find out there is no signal). */
    val sure: Boolean = true,
    /** Out of reach only because the first look at the server was given up (a slow first
     *  connection): its answer may still come. Until it has, or has failed, a song asked for
     *  that has nothing on the phone to give way to is left to its own tries. */
    val late: Boolean = false,
) {
    /** Nothing should be expected of the server (Windows' `is_offline`). */
    val offline: Boolean get() = manual || unreachable

    /** The title bar's pill: by hand, or out of reach once known and not the home network's. */
    fun pill(blocked: Boolean): Boolean = offline && (manual || (sure && !blocked))
}

/**
 * Notices that the server has stopped answering, and that it is back, as Windows does
 * (`set_unreachable`, `check_connection` and `check_server` in src/offline.rs).
 *
 * A request that couldn't reach the server is a reason to ask it straight away whether it is
 * there (a ping), not proof that it isn't: one cover timing out is not the server gone. If
 * the ping fails too, the server is out of reach: everything that asks "offline?" says yes
 * (only what is on the phone plays, changes are held, fetching ahead stops), and the server
 * is asked again, quietly, until it answers.
 *
 * **It is back only when a check has returned a real, successful answer**, exactly as
 * Windows has it. Not when something answered a request (a proxy's error page in front of a
 * server that is down is an answer to the request and not from the server: counting it used
 * to announce "Back online", start the downloads and the sender, and then drop back to
 * offline when the check behind it was found not to be a real answer); such an answer is
 * only a reason to ask now rather than at the next turn. And not when the check itself comes
 * back as an error, whatever kind: Windows' `check_connection` takes any error but a refused
 * sign-in as "still out of reach". When it is back, `cameOnline` runs: held changes are
 * sent, downloads carry on, failed pages and covers are asked for again.
 *
 * Only a sign-in the server refuses signs anyone out (`signInGone`), as on Windows, which
 * then asks for the password again.
 *
 * **Asked only while there is a reason to know** (`wanted`: the app in front, something
 * playing or meant to be, downloads or held changes waiting), **and less often the longer it
 * has been gone** ([againAfter]): a phone left in a drawer out of reach of its server does
 * not ping it four times a minute for ever.
 *
 * **Each check belongs to the account it was made for**: an answer that arrives after that
 * account has gone ([reset]) changes nothing.
 *
 * Offline mode switched on by hand asks nothing at all. Switched off, the server is asked
 * whether it is really there before it is assumed to be, **and until it has answered the
 * app is still offline** (out of reach, and not sure of it: see [manual]); if it is there,
 * `caughtUp` runs (held changes are sent, downloads carry on), as Windows' `check_connection`
 * catches up after any check that finds the server, but nothing says "Back online": the
 * switch was in the person's hand. If it isn't, it is out of reach, and its coming back is
 * the usual one.
 */
class ServerWatch(
    private val scope: CoroutineScope,
    /** Asks the server whether it is there; throws the request's error if not. */
    private val ping: suspend () -> Unit,
    private val cameOnline: () -> Unit,
    private val signInGone: () -> Unit,
    /** Whether asking can do any good (Android 17, a server on the home network and no
     *  permission to reach it: it can't; asking resumes when it is allowed). */
    private val mayAsk: () -> Boolean = { true },
    private val againMillis: Long = AGAIN_MILLIS,
    private val caughtUp: () -> Unit = {},
    /** The first ask after an account is taken on: the same question, given up on sooner
     *  (see [begin]). */
    private val firstPing: suspend () -> Unit = ping,
    /** How long the first ask is waited for before it is given up (0: as long as the request
     *  itself may take). Given up, its answer is still listened for: see [firstAsk]. */
    private val firstGivesUpAfter: Long = 0L,
    /** Whether there is a reason to know now whether the server is back (see the class). */
    private val wanted: () -> Boolean = { true },
    /** The clock the time out of reach is counted on (milliseconds). */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** The music login is set aside (P89): asks are refused by the phone itself, unsent. */
    private val setAside: () -> Boolean = { false },
) {
    enum class Heard { THERE, GONE, NOTHING }

    /** P93: core's check of the set-aside login ended ([checked]); only it reaches the server. */
    fun musicChecked(heard: Heard) {
        if (heard == Heard.NOTHING) return
        synchronized(lock) {
            applied = turns.incrementAndGet()
            if (heard == Heard.THERE) answered() else null.also { switchedOff = false; gone() }
        }?.invoke()
    }

    /** P93b: the set-aside login was renewed (accepted): "Back online" now, if it was held back for it. */
    fun renewed(): Boolean = synchronized(lock) { (owed && !now.value.offline).also { owed = false } }.also { if (it) cameOnline() }

    private val now = MutableStateFlow(Reach())
    val state: StateFlow<Reach> = now.asStateFlow()

    val offline: Boolean get() = now.value.offline

    private var asking: Job? = null
    private var loop: Job? = null
    private val lock = Any()

    /** Step the periodic delay and the age used for its backoff together. First-ask
     *  timeouts, stale requests and the work itself keep their own clocks and threads. */
    internal interface PollTimer {
        val now: Long
        suspend fun waitFor(millis: Long)
    }
    @Volatile internal var pollTimerForTests: PollTimer? = null
    private fun pollNow() = pollTimerForTests?.now ?: clock()

    /** A test can let an ask finish before advancing to the next turn. */
    internal fun lastAskForTests(): Job? = synchronized(lock) { asking }

    /**
     * **One ask at a time, and the newest answer wins.** Each ask takes the next number as it
     * begins; an answer is acted on only if no ask begun after it has already been. The
     * loop's periodic ask used to go out beside whatever [check] had in flight: a slow one
     * that failed after a quicker, later one had succeeded put the app back out of reach.
     *
     * **Asking whether it is the newest, and acting on it, are one step** under [lock], for
     * every way an ask can end (also "may not ask", which used to skip the question): asked
     * first and acted on after, an ask that had been given up for a newer one could still put
     * its answer over the newer one's. Everything else that changes [state] takes the same
     * lock; what is to be told to the rest of the app is told after it is let go.
     */
    private val turns = java.util.concurrent.atomic.AtomicLong()
    private var applied = 0L

    /** When the ask now in flight began (by [clock]). */
    @Volatile private var askedAt = 0L

    /**
     * Asks, unless an ask is already in flight. `afresh`: something has just happened that
     * makes an answer worth having now (the app came to the front, Play, a network came
     * back); an ask that has been out a while may be hanging on a connection that will never
     * answer, and is then given up for a new one.
     */
    private fun ask(first: Boolean = false, afresh: Boolean = false) {
        synchronized(lock) {
            val out = asking
            if (out?.isActive == true) {
                if (!afresh || clock() - askedAt < STALE_ASK_MILLIS) return
                out.cancel()
            }
            askedAt = clock()
            asking = scope.launch { askOnce(first) }
        }
    }

    /** Moves on whenever the account does: a check made for an earlier one changes nothing. */
    private val generation = java.util.concurrent.atomic.AtomicLong()

    /** When the server was found out of reach (by [pollNow]). */
    @Volatile private var goneAt = 0L

    /** Offline mode has just been switched off, and the server not yet heard from. */
    @Volatile private var switchedOff = false

    /** The server was taken to be out of reach without being asked (no network at
     *  start-up): its first answer is not a return worth announcing. */
    @Volatile private var assumed = false

    /** Back while the sign-in was set aside: "Back online" waits for its renewal ([renewed]). */
    private var owed = false

    /**
     * An account has just been taken on (the app has started, or someone signed in). If the
     * phone has no network at all, the server is out of reach **from this instant**: nothing
     * waits to find that out. Otherwise it is asked at once, and given less time than usual to
     * answer; until it has answered or failed to, the state says it isn't [Reach.sure].
     */
    fun begin(networkThere: Boolean) {
        synchronized(lock) {
            if (now.value.manual) return
            if (networkThere) {
                now.value = now.value.copy(sure = false)
            } else {
                assumed = true
                gone()
            }
        }
        // (Asked all the same with no network: a server on the phone itself, or over a link
        // Android doesn't count as a network, answers.)
        if (networkThere) ask(first = true) else check()
    }

    /** The phone has lost its network: the server is out of reach until it answers. */
    fun noNetwork() = synchronized(lock) {
        if (!now.value.manual && (!now.value.unreachable || now.value.late)) gone()
    }

    /**
     * Offline mode, by hand, as Settings has it. **Switched off, the app is not online yet**:
     * it is out of reach, and not sure of it, until a check of the server has succeeded
     * (given the few seconds the first check after start-up gets). Until then nothing that
     * waits on "no longer offline" is let go: the sender of held changes, the downloads. It
     * used to become "online" the instant the switch moved, on no evidence, and the sender
     * and the downloads started against a server nobody had heard from.
     */
    fun manual(on: Boolean) {
        synchronized(lock) {
            val was = now.value
            if (was.manual == on) return
            if (on) {
                switchedOff = false; owed = false
                now.value = was.copy(manual = true, late = false)
                return
            }
            // (Its first answer after this is no return worth announcing: see [answered].)
            switchedOff = true
            goneAt = pollNow()
            now.value = was.copy(manual = false, unreachable = true, sure = false, late = false)
        }
        ask(first = true, afresh = true)
    }

    /**
     * A request got an answer of some kind (true), or couldn't reach the server at all
     * (false). Neither settles anything by itself: an answer while the server is taken to be
     * out of reach is a reason to ask it now whether it is really back (the answer may be a
     * proxy's page), and a failure while it is taken to be there, a reason to ask whether it
     * has gone.
     */
    fun reached(ok: Boolean) {
        if (ok == now.value.unreachable) check()
    }

    /** Asks the server now whether it is there (once at a time). */
    fun check() {
        if (now.value.manual) return
        ask()
    }

    /** Something now wants to know (the app has come to the front, Play was pressed): if the
     *  server is out of reach it is asked now, not at the loop's next turn. */
    fun nudge() {
        if (now.value.unreachable && !now.value.manual) ask(afresh = true)
    }

    /** The phone has a network again, or may now reach the home network: worth asking. */
    fun networkBack() {
        if (now.value.unreachable && !now.value.manual) ask(afresh = true)
    }

    /** Whoever was signed in has gone: what was found out about their server goes too. */
    fun reset() {
        generation.incrementAndGet()
        synchronized(lock) {
            loop?.cancel()
            loop = null
            asking?.cancel()
            asking = null
            assumed = false; owed = false
            now.value = now.value.copy(unreachable = false, sure = true, late = false)
        }
    }

    private suspend fun askOnce(first: Boolean = false) {
        val asked = generation.get()
        val turn = turns.incrementAndGet()
        val aside = setAside()
        // (May not be asked: the same as no answer.)
        val error: ApiError? = if (!mayAsk()) {
            NOT_ASKED
        } else {
            if (first && firstGivesUpAfter > 0) firstAsk(asked) else try {
                if (first) firstPing() else ping()
                null
            } catch (e: ApiError) {
                e
            }
        }
        val tell: (() -> Unit)? = synchronized(lock) {
            // The account this was asked for has gone meanwhile: its answer is nobody's.
            if (generation.get() != asked) return
            // An ask begun after this one has already been answered: this answer is the older
            // news, and changes nothing. Asked and acted on in one step (see [turns]).
            if (turn < applied) return
            applied = turn
            when (heard(error, aside)) {
                Heard.THERE -> answered()
                Heard.NOTHING -> null
                // No answer, an error page from something in front of the server, or an
                // error from the server itself: none of those is the server back, and none a
                // reason to sign out (Windows' check_connection). Carry on with what's on the
                // phone and keep asking.
                Heard.GONE -> {
                    switchedOff = false
                    gone(late = error === TOO_SLOW)
                    null
                }
            }
        }
        tell?.invoke()
        if (error?.signInRefused == true) signInGone()
    }

    /**
     * The first ask after an account is taken on, given up after [firstGivesUpAfter] (the car,
     * started in a dead spot, is shown what is on the phone without waiting longer), **but not
     * thrown away**: a slow first connection that answers a moment after it was given up is the
     * server there, and the watch takes its next turn at once ([lateAnswer]) rather than leave
     * the app out of reach until its own turn fifteen seconds on. (A late answer used to be
     * dropped with the ask: with only the car browsing, the server was heard from about 19 s
     * after the car's first request, P74 R16.) The answer is asked after again rather than taken
     * as it stands, so it goes through the one way of asking and the newest answer still wins.
     */
    private suspend fun firstAsk(asked: Long): ApiError? {
        val reply = scope.async {
            try {
                firstPing()
                null
            } catch (e: ApiError) {
                e
            }
        }
        val inTime = try {
            withTimeoutOrNull(firstGivesUpAfter) { reply.join(); true } == true
        } catch (e: CancellationException) {
            // This ask was given up for a newer one, or the account has gone: so is its reply.
            reply.cancel()
            throw e
        }
        if (inTime) return reply.await()
        // (A refusal of the login is the server's answer too: see [heard].)
        scope.launch { if (reply.await().let { it == null || it.signInRefused }) lateAnswer(asked) else noAnswer(asked) }
        return TOO_SLOW
    }

    /** The server answered an ask that had been given up (see [firstAsk]): if it is still taken
     *  to be out of reach, for the same account, it is asked again now, if something wants to
     *  know (as every other ask; else when that changes: see [nudge]). */
    private fun lateAnswer(asked: Long) {
        if (generation.get() != asked) return
        if (now.value.unreachable && !now.value.manual && wanted()) ask(afresh = true)
    }

    /** That ask has failed after all: nothing more is to come of it. */
    private fun noAnswer(asked: Long) = synchronized(lock) {
        if (generation.get() == asked && now.value.late) now.value = now.value.copy(late = false)
    }

    /** The server answered a ping: back, if it was out of reach; caught up with, if offline
     *  mode has just been switched off. Under [lock]; returns what is to be told after it. */
    private fun answered(): (() -> Unit)? {
        if (now.value.manual) return null
        // Found there straight after offline mode was switched off: caught up with, and
        // nothing said (the switch was in the person's hand).
        val quiet = switchedOff
        switchedOff = false
        if (now.value.unreachable) return back(quiet)
        if (!now.value.sure) now.value = now.value.copy(sure = true)
        return if (quiet) caughtUp else null
    }

    /** Under [lock]. */
    private fun gone(late: Boolean = false) {
        if (now.value.manual) return
        if (!now.value.unreachable) goneAt = pollNow()
        now.value = now.value.copy(unreachable = true, sure = true, late = late)
        if (loop?.isActive == true) return
        loop = scope.launch {
            while (true) {
                // Less often the longer it has been gone.
                val wait = againAfter(pollNow() - goneAt, againMillis)
                pollTimerForTests?.waitFor(wait) ?: delay(wait)
                if (!now.value.unreachable) break
                // And only while something wants to know: with the app out of sight, nothing
                // playing and nothing waiting, the server is left alone (and asked at once
                // when that changes: see [nudge]).
                // (Through the one way of asking: never beside an ask already out.)
                if (!now.value.manual && mayAsk() && wanted()) ask()
            }
        }
    }

    /** Under [lock]; returns what is to be told after it. */
    private fun back(quiet: Boolean): (() -> Unit)? {
        val was = now.value
        if (!was.unreachable) return null
        now.value = was.copy(unreachable = false, sure = true, late = false)
        loop?.cancel()
        loop = null
        // Taken to be out of reach only because the phone had no network when the app
        // started (or `quiet`: only until this check, offline mode having just been switched
        // off): caught up with, and nothing said.
        if (assumed || quiet) {
            assumed = false
            return caughtUp
        }
        if (setAside()) { owed = true; return caughtUp }
        return cameOnline
    }

    companion object {
        /** A refused sign-in is the server answering (Windows), unless set aside before: unsent. */
        fun heard(error: ApiError?, asideBefore: Boolean): Heard = when {
            error == null -> Heard.THERE
            error.signInRefused -> if (asideBefore) Heard.NOTHING else Heard.THERE
            else -> Heard.GONE
        }

        /** Core's check (`Subsonic.checkLogin`): yes or no, there; asked and no answer, gone. */
        fun checked(outcome: String?, asked: Boolean): Heard = when (outcome) {
            "accepted", "refused" -> Heard.THERE
            null -> Heard.NOTHING
            else -> if (asked) Heard.GONE else Heard.NOTHING
        }

        /** An ask that may not be made (see `mayAsk`). */
        private val NOT_ASKED = ApiError.Network("Not asked.")

        /** The first ask, given up (see `firstGivesUpAfter`). */
        private val TOO_SLOW = ApiError.Network("It took too long to answer.")

        /** How often the server is asked again when it has just gone out of reach, as on
         *  Windows. */
        const val AGAIN_MILLIS = 15_000L

        /** How long an ask may have been out before something wanting an answer now gives
         *  it up for a new one. */
        const val STALE_ASK_MILLIS = 4_000L

        /**
         * How long to wait before asking again, the server having been out of reach for
         * `goneFor` milliseconds: Windows' fifteen seconds for the first two minutes (a
         * tunnel, a lift, a router restarting), every half minute up to ten, every minute up
         * to an hour, and every five minutes after that.
         */
        fun againAfter(goneFor: Long, first: Long = AGAIN_MILLIS): Long = when {
            goneFor < 2 * 60_000L -> first
            goneFor < 10 * 60_000L -> 2 * first
            goneFor < 60 * 60_000L -> 4 * first
            else -> 20 * first
        }
    }
}
