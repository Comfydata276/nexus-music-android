package org.medianexus.music.nexus

/**
 * Debug builds only: one line per step of a press steered from another device, on the wall
 * clock, under the tag `NexusTrace` (P40: where the seconds go when a PC steers a locked or
 * backgrounded phone). Nothing in a release build.
 */
internal object LinkTrace {
    fun stamp(what: String) {
        if (!org.medianexus.music.BuildConfig.DEBUG) return
        android.util.Log.d("NexusTrace", "${System.currentTimeMillis()} ${Thread.currentThread().name} $what")
    }
}
