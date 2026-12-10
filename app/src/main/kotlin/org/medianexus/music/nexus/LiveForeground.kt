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
) : Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private val started = mutableSetOf<Activity>()
    private val foreground = MutableStateFlow(false)
    val visible = foreground.asStateFlow()
    private val replacementDidNotStart = Runnable {
        val vis = started.isNotEmpty()
        if (!vis) linkLog?.activity(false)
        foreground.value = vis
    }

    override fun onActivityStarted(activity: Activity) {
        val was = foreground.value
        started.add(activity)
        main.removeCallbacks(replacementDidNotStart)
        if (!was) linkLog?.activity(true)
        foreground.value = true
    }

    override fun onActivityStopped(activity: Activity) {
        if (!started.remove(activity) || started.isNotEmpty()) return
        if (activity.isChangingConfigurations) {
            // The replacement normally starts immediately. Bound the gap in case it never starts.
            main.postDelayed(replacementDidNotStart, 1_000)
        } else {
            linkLog?.activity(false)
            foreground.value = false
        }
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
