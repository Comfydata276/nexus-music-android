package org.medianexus.music.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.io.File
import java.security.MessageDigest

/**
 * What Android reads of an APK file and of the running app, for [Verdict]: the package, its
 * version, and the certificates it is signed with (each by its SHA-256, as `apksigner
 * verify --print-certs` shows it). Read from the file **before** it is handed to Android.
 */
object Apk {
    data class Read(val packageName: String?, val versionCode: Long?, val versionName: String?, val signers: Set<String>?)

    /** The file as Android reads an app; all null if it cannot. */
    fun read(context: Context, file: File): Read {
        val pm = context.packageManager
        val info = archive(pm, file, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: return Read(null, null, null, null)
        // Some Android versions read no signing details from a file with the flag above: the
        // older flag then reads its certificates (the same ones, for a file signed as ours).
        val signers = signersOf(info) ?: archive(pm, file, @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES)?.let { legacySigners(it) }
        return Read(info.packageName, info.longVersionCode, info.versionName, signers)
    }

    /** The running app's own signing certificates. */
    fun own(context: Context): Set<String> {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else {
            @Suppress("DEPRECATION") pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }
        return signersOf(info).orEmpty()
    }

    /** The running app's versionCode, as Android has it installed. */
    fun installedCode(context: Context): Long {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            else @Suppress("DEPRECATION") pm.getPackageInfo(context.packageName, 0)
        return info.longVersionCode
    }

    private fun archive(pm: PackageManager, file: File, flags: Int): PackageInfo? = try {
        if (Build.VERSION.SDK_INT >= 33) pm.getPackageArchiveInfo(file.path, PackageManager.PackageInfoFlags.of(flags.toLong()))
        else @Suppress("DEPRECATION") pm.getPackageArchiveInfo(file.path, flags)
    } catch (_: RuntimeException) {
        null
    }

    /** The certificates the APK's contents are signed with (the current signer, after any
     *  rotation), or null if Android gave none. */
    private fun signersOf(info: PackageInfo): Set<String>? =
        info.signingInfo?.apkContentsSigners?.takeIf { it.isNotEmpty() }?.map(::sha256)?.toSet()

    @Suppress("DEPRECATION")
    private fun legacySigners(info: PackageInfo): Set<String>? = info.signatures?.takeIf { it.isNotEmpty() }?.map(::sha256)?.toSet()

    private fun sha256(signature: Signature): String =
        MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
}
