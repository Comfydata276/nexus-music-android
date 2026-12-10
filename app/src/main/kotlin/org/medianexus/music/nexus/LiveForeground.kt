package org.medianexus.music.nexus

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Synchronous, single-value state for the phone's live-line use (P86b).
 *
 * Updates to [Snapshot.foreground], [Snapshot.playing] and [Snapshot.holding] compute
 * [Snapshot.quietSince] atomically in one CAS, so no reader can see `eligible == false`
 * while `quietSince` is still unset. A cold process with all three false starts with
 * `quietSince == null` and never arms a quiet grace until it has been eligible.
 */
internal class LiveUseState(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    data class Snapshot(
        val foreground: Boolean = false,
        val playing: Boolean = false,
        /** Constant `false` until a later slice (B1r) supplies a follower hold via [setHolding]. */
        val holding: Boolean = false,
        val quietSince: Long? = null,
    ) {
        val eligible: Boolean get() = foreground || playing || holding
    }

    private val state = MutableStateFlow(Snapshot())
    val snapshots = state.asStateFlow()
    val current: Snapshot get() = state.value

    fun setForeground(value: Boolean): Snapshot = update { it.copy(foreground = value) }
    fun setPlaying(value: Boolean): Snapshot = update { it.copy(playing = value) }
    fun setHolding(value: Boolean): Snapshot = update { it.copy(holding = value) }

    private fun update(transform: (Snapshot) -> Snapshot): Snapshot {
        while (true) {
            val before = state.value
            val next = transform(before)
            val quietSince = when {
                next.eligible -> null
                before.eligible -> clock()
                else -> before.quietSince
            }
            val settled = next.copy(quietSince = quietSince)
            if (state.compareAndSet(before, settled)) return settled
        }
    }
}

/** Process visibility for the live line. Android calls these methods on main. */
internal class LiveForeground(
    private val use: LiveUseState = LiveUseState(),
) : Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private val started = mutableSetOf<Activity>()
    private val foreground = MutableStateFlow(false)
    val visible = foreground.asStateFlow()
    private val replacementDidNotStart = Runnable { setVisible(started.isNotEmpty()) }

    private fun setVisible(value: Boolean) {
        use.setForeground(value)
        foreground.value = value
    }

    override fun onActivityStarted(activity: Activity) {
        started.add(activity)
        main.removeCallbacks(replacementDidNotStart)
        setVisible(true)
    }

    override fun onActivityStopped(activity: Activity) {
        if (!started.remove(activity) || started.isNotEmpty()) return
        if (activity.isChangingConfigurations) {
            // The replacement normally starts immediately. Bound the gap in case it never starts.
            main.postDelayed(replacementDidNotStart, 1_000)
        } else {
            setVisible(false)
        }
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
