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
class Installer(private val context: Context, private val gate: InstallGate = InstallGate.app) {
    /**
     * Copies `file` into a new session as an update of this app, hashing the bytes as they go
     * in (review of P41, M2: the bytes verified are the bytes installed). `opened` is told the
     * session's number as soon as Android gives it (before anything can be answered for it).
     *
     * Then, in this order (review of P41, round 2, M1): **everything that blocks is done first**
     * (the result's sender is made, and `slow` reads the permission and Android Auto's provider,
     * with its deadline); **then, under the [InstallGate], the last decision** (`lastLook`, from
     * facts held in memory and those just read) **and `session.commit()`, with nothing between**.
     * If the bytes are not `sha256`, or `lastLook` gives a reason, the session is abandoned and
     * nothing is committed.
     */
    @Throws(IOException::class)
    fun commit(file: File, sha256: String, opened: (Int) -> Unit, committed: (Int) -> Unit, slow: () -> Updater.Slow, lastLook: (Updater.Slow) -> String?): Updater.Committed {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(file.length())
            setInstallReason(android.content.pm.PackageManager.INSTALL_REASON_USER)
            // (A debug build can be made to ask for the person's tap, for the rig's walk of
            // Android's confirmation; a release build never does: DebugUpdates.)
            setRequireUserAction(if (DebugUpdates.requireConfirm(context)) PackageInstaller.SessionParams.USER_ACTION_REQUIRED else PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            if (Build.VERSION.SDK_INT >= 34) setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
        }
        val id = installer.createSession(params)
        var handedOff = false
        try {
            opened(id)
            installer.openSession(id).use { session ->
                val copied = file.inputStream().use { input ->
                    session.openWrite("base.apk", 0, file.length()).use { out ->
                        copyHashing(input, out).also { session.fsync(out) }
                    }
                }
                if (!copied.equals(sha256, ignoreCase = true)) {
                    installer.abandonSession(id)
                    return Updater.Committed.NotTheBytes
                }
                // Everything that blocks, before the last look: the result's sender, the
                // permission, Android Auto's provider (with its deadline).
                val answer = Intent(context, InstallResult::class.java).setPackage(context.packageName)
                // (Mutable: Android writes the outcome into it.)
                val sender = PendingIntent.getBroadcast(context, id, answer, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender
                val facts = slow()
                // The last look and the commit, under the gate, nothing between.
                val why = gate.commit {
                    lastLook(facts) ?: run {
                        session.commit(sender)
                        handedOff = true
                        committed(id)
                        null
                    }
                }
                if (why != null) {
                    installer.abandonSession(id)
                    return Updater.Committed.NotNow(why)
                }
            }
        } catch (e: Exception) {
            if (!handedOff) runCatching { installer.abandonSession(id) }
            throw e as? IOException ?: IOException(e)
        }
        return Updater.Committed.Done(id, gate.lastHeldMs)
    }

    /** This app's sessions Android holds now (their numbers). */
    fun sessions(): List<Int> = context.packageManager.packageInstaller.mySessions.map { it.sessionId }

    /** Abandons session `id` where Android allows it; whether Android still holds it after.
     *  (Android lets a session waiting for the person's tap go a moment after it is asked: on
     *  Android 17 its answer, "cancelled", came within half a second. Asked for up to a second.) */
    fun abandon(id: Int): Boolean {
        val installer = context.packageManager.packageInstaller
        runCatching { installer.abandonSession(id) }
        repeat(10) {
            if (runCatching { installer.getSessionInfo(id) == null }.getOrDefault(false)) return false
            Thread.sleep(100)
        }
        return true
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
}

/** What Android says of an install handed to it. */
class InstallResult : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        // (Every answer is a line in Diagnostics, whether or not an updater is running to act on it.)
        context.graph.diagnostics.note("Update: Android's answer to the install (session ${intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)}): ${statusName(status)}", now = true)
        val confirm = if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
        } else {
            null
        }
        // (The session it is about: the updater acts only on its own attempt's, review of P41,
        // round 2, M3.)
        val session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (DebugUpdates.installerFault(context) == "drop-results") {
            context.graph.diagnostics.note("Update: (debug) withheld Android's result for session $session", now = true)
            return
        }
        InstallReplies.receive(session, status, confirm)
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
        context.graph.carLog.cause("Android putting an update in place")
        context.graph.carLog.replaced(org.medianexus.music.BuildConfig.VERSION_NAME)
        context.graph.updates?.replaced()
        // (A debug build can be told to try opening itself here, to find out whether Android
        // lets it: update/DebugUpdates.kt. A release build never does.)
        DebugUpdates.afterReplaced(context)
    }
}
