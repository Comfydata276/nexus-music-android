package org.medianexus.music.update

/**
 * **What a downloaded update must pass before it is handed to Android.** All of: it came over
 * HTTPS from the addresses the core allows (`Fetch`, before a byte is kept); it is the size
 * and SHA-256 the release states (GitHub's `digest`, as the Windows app checks its installer);
 * it is this app's package; its version is the one offered, and so above the installed one
 * (never a downgrade, never the same); and **it is signed with the same certificate as the
 * running app**, read from the file before Android is given it, so that a wrong file meets a
 * refusal in the app's own words and not a system error. A file that fails is deleted and
 * the reason noted (update/Updater.kt). Pure: the facts are read elsewhere (update/Apk.kt).
 */
object Verdict {
    /** Why a download was refused. The name is what Diagnostics says. */
    enum class Refusal(val noted: String) {
        /** A fetch went somewhere the core does not allow (refused before anything was kept). */
        ADDRESS("an address the updater may not use"),
        /** More or fewer bytes than the release states. */
        SIZE("not the size the release states"),
        /** The release states a size no build comes near ([Updater.MAX_APK_BYTES]). */
        TOO_LARGE("larger than any build could be (over 200 MB)"),
        /** The release states no SHA-256, or one that is not 64 hex characters. */
        NO_CHECKSUM("the release states no SHA-256 for it"),
        /** Not the bytes the release states. */
        CHECKSUM("not the SHA-256 the release states"),
        /** Android could not read it as an app. */
        UNREADABLE("not an app Android can read"),
        /** Another app altogether. */
        OTHER_PACKAGE("another app's package"),
        /** The same version as the one installed. */
        SAME_VERSION("the version already installed"),
        /** Below the one installed. */
        LOWER_VERSION("older than the version installed"),
        /** Above the installed one, but not the version it was offered as. */
        NOT_THE_OFFER("not the version it was offered as"),
        /** Signed with another certificate than the running app (or its signers unreadable). */
        OTHER_SIGNER("signed with another certificate than this app"),
    }

    /** What is known of a downloaded file. Null where it could not be read. */
    data class Facts(
        val statedSize: Long,
        val statedSha256: String?,
        val size: Long,
        val sha256: String,
        val packageName: String?,
        val versionCode: Long?,
        val versionName: String?,
        /** SHA-256 of each certificate the file is signed with, lower-case hex. */
        val signers: Set<String>?,
    )

    /** What it must match: this app as it runs, and the offer it was downloaded for. */
    data class Expected(
        val packageName: String,
        val installedCode: Long,
        val signers: Set<String>,
        val offered: Version,
        /** The core's code for [offered]. */
        val offeredCode: Long,
    )

    /** The first rule `facts` breaks, or null when it may be installed. */
    fun judge(facts: Facts, expected: Expected): Refusal? {
        val stated = facts.statedSha256?.lowercase()
        return when {
            stated == null || stated.length != 64 || !stated.all { it in '0'..'9' || it in 'a'..'f' } -> Refusal.NO_CHECKSUM
            facts.size != facts.statedSize -> Refusal.SIZE
            facts.sha256.lowercase() != stated -> Refusal.CHECKSUM
            facts.packageName == null || facts.versionCode == null -> Refusal.UNREADABLE
            facts.packageName != expected.packageName -> Refusal.OTHER_PACKAGE
            facts.versionCode == expected.installedCode -> Refusal.SAME_VERSION
            facts.versionCode < expected.installedCode -> Refusal.LOWER_VERSION
            facts.versionCode != expected.offeredCode || facts.versionName != expected.offered.toString() -> Refusal.NOT_THE_OFFER
            facts.signers.isNullOrEmpty() || expected.signers.isEmpty() || facts.signers != expected.signers -> Refusal.OTHER_SIGNER
            else -> null
        }
    }
}
