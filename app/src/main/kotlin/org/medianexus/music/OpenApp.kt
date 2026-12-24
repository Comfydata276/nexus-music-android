package org.medianexus.music

import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * The app's screen, asked for in the icon's own words, from everywhere outside it: the
 * notifications, the system's media controls, the car's error buttons, a song asked for by voice, a
 * Jam's link. **In the same words Android brings the app forward as it stands**, whatever is on top
 * of our screen (one of its own questions, say). In any other words it adds a second screen there,
 * and the first, stopping after the second has started, takes the player off the screen with it.
 */
fun openAppIntent(context: Context): Intent =
    Intent.makeMainActivity(ComponentName(context, MainActivity::class.java)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
