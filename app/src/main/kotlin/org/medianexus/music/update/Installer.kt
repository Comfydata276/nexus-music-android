package org.medianexus.music.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File
import java.io.IOException
import org.medianexus.music.graph

/**
 * Hands a verified update to Android: one PackageInstaller session, **asking that no tap be
 * needed** (`USER_ACTION_NOT_REQUIRED`). Android grants that for an app updating itself that
 * holds "install unknown apps" and `UPDATE_PACKAGES_WITHOUT_USER_ACTION`, when the new build
 * targets an API level recent enough for the phone's Android (Android 12: 29; 13: 30; 14:
 * 31; 15: 33; 16: 34; 17: 35; this app targets 37). When it is not granted Android answers
 * that the person must confirm ([InstallResult]), and the updater keeps the update and asks
 * the next time the app is on screen; it never throws a system screen over anything else.
 *
 * Android then stops this app and replaces it. What it says comes to [InstallResult]; the new
 * build's first word is [Replaced].
 */
class Installer(private val context: Context) {
    /**
     * Copies `file` into a session as an update of this app, hashing the bytes as they go in
     * (review of P41, M2: the bytes verified are the bytes installed); if they are not
     * `sha256`, or `lastLook` (the moment decided again, live) gives a reason not to, the session
     * is abandoned and nothing is committed. Otherwise commits it.
     */
    @Throws(IOException::class)
    fun commit(file: File, sha256: String, lastLook: () -> String?): Updater.Committed {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(file.length())
            setInstallReason(android.content.pm.PackageManager.INSTALL_REASON_USER)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            if (Build.VERSION.SDK_INT >= 34) setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                val copied = file.inputStream().use { input ->
                    session.openWrite("base.apk", 0, file.length()).use { out ->
                        copyHashing(input, out).also { session.fsync(out) }
                    }
                }
                if (!copied.equals(sha256, ignoreCase = true)) {
                    installer.abandonSession(id)
                    return Updater.Committed.NOT_THE_BYTES
                }
                // The last look, immediately before Android is given it.
                if (lastLook() != null) {
                    installer.abandonSession(id)
                    return Updater.Committed.NOT_NOW
                }
                val answer = Intent(context, InstallResult::class.java).setPackage(context.packageName)
                // (Mutable: Android writes the outcome into it.)
                val sender = PendingIntent.getBroadcast(context, id, answer, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                session.commit(sender.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e as? IOException ?: IOException(e)
        }
        return Updater.Committed.COMMITTED
    }

    companion object {
        /** Copies `input` to `output`, and gives the SHA-256 of what was written, as hex. */
        fun copyHashing(input: java.io.InputStream, output: java.io.OutputStream): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                output.write(buffer, 0, n)
                digest.update(buffer, 0, n)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }

    /** Sessions of this app's left from before (a process that died with one open). */
    fun abandonLeftOver() {
        val installer = context.packageManager.packageInstaller
        for (session in installer.mySessions) runCatching { installer.abandonSession(session.sessionId) }
    }
}

/** What Android says of an install handed to it. */
class InstallResult : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        // (Every answer is a line in Diagnostics, whether or not an updater is running to act on it.)
        context.graph.diagnostics.note("Update: Android's answer to the install: ${statusName(status)}", now = true)
        val confirm = if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
        } else {
            null
        }
        context.graph.updates?.installAnswered(status, confirm)
    }
}

/** PackageInstaller's statuses, by name. */
internal fun statusName(status: Int): String = when (status) {
    PackageInstaller.STATUS_SUCCESS -> "installed"
    PackageInstaller.STATUS_PENDING_USER_ACTION -> "asks the person to confirm"
    PackageInstaller.STATUS_FAILURE_ABORTED -> "cancelled"
    PackageInstaller.STATUS_FAILURE_BLOCKED -> "blocked"
    PackageInstaller.STATUS_FAILURE_CONFLICT -> "conflict"
    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "incompatible"
    PackageInstaller.STATUS_FAILURE_INVALID -> "invalid"
    PackageInstaller.STATUS_FAILURE_STORAGE -> "no storage"
    else -> "failed ($status)"
}

/** The new build has replaced the old: Android wakes it with this. The updater notes the
 *  install as it starts (it compares the version it was installing with its own). */
class Replaced : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        // (The process is kept a few seconds: the updater decides, once it has seen whether
        // Android opened the app by itself, whether to say the update is in.)
        val pending = goAsync()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ pending.finish() }, Updater.CAME_BACK_MS + 2_000)
        context.graph.diagnostics.note("Update: Android put ${org.medianexus.music.BuildConfig.VERSION_NAME} in place", now = true)
        context.graph.updates?.replaced()
        // (A debug build can be told to try opening itself here, to find out whether Android
        // lets it: update/DebugUpdates.kt. A release build never does.)
        DebugUpdates.afterReplaced(context)
    }
}
