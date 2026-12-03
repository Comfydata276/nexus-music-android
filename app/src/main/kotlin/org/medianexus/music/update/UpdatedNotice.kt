package org.medianexus.music.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.medianexus.music.R

/**
 * After "Update now", on the Android versions that leave the app closed: "Nexus Music was
 * updated to <version>. Tap to open.", on a quiet channel of its own (no sound, no pop-up),
 * gone when tapped or when the app is opened. If notifications are not allowed, nothing else
 * is done about it.
 */
object UpdatedNotice {
    private const val CHANNEL = "updates"
    private const val ID = 4141

    fun post(context: Context, version: String): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.update_channel_notices), NotificationManager.IMPORTANCE_LOW),
        )
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return false
        val tap = PendingIntent.getActivity(context, ID, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_bars)
            .setContentTitle(context.getString(R.string.update_notice_title, version))
            .setContentText(context.getString(R.string.update_notice_text, version))
            .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(R.string.update_notice_text, version)))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        return try {
            manager.notify(ID, notice)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    fun clear(context: Context) = NotificationManagerCompat.from(context).cancel(ID)
}
