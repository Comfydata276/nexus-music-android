package org.medianexus.music.nexus

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Process visibility for the live line. Android calls these methods on main. */
internal class LiveForeground(
    private val linkLog: LinkLog? = null,
    private val screenOn: () -> Boolean = { true },
    private val locked: () -> Boolean = { false },
) : Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private val started = mutableSetOf<Activity>()
    private val foreground = MutableStateFlow(false)
    val visible = foreground.asStateFlow()
    private val replacementDidNotStart = Runnable {
        val vis = started.isNotEmpty()
        if (foreground.value != vis) {
            foreground.value = vis
            linkLog?.activity(vis, screenOn(), locked())
        }
    }

    override fun onActivityStarted(activity: Activity) {
        val was = foreground.value
        started.add(activity)
        main.removeCallbacks(replacementDidNotStart)
        foreground.value = true
        if (!was) linkLog?.activity(true, screenOn(), locked())
    }

    override fun onActivityStopped(activity: Activity) {
        if (!started.remove(activity) || started.isNotEmpty()) return
        if (activity.isChangingConfigurations) {
            // The replacement normally starts immediately. Bound the gap in case it never starts.
            main.postDelayed(replacementDidNotStart, 1_000)
        } else {
            foreground.value = false
            linkLog?.activity(false, screenOn(), locked())
        }
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
