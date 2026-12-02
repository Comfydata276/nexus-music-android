package org.medianexus.music.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.medianexus.music.update.Verdict.Refusal

/** Each of the checks a downloaded update must pass (update/Verdict.kt), refused by name. */
class VerdictTest {
    private val sha = "ab".repeat(32)
    private val ours = setOf("11".repeat(32))
    private val expected = Verdict.Expected("org.medianexus.music", installedCode = 9000, signers = ours, offered = Version(0, 9, 1), offeredCode = 9001)
    private val sound = Verdict.Facts(statedSize = 100, statedSha256 = sha, size = 100, sha256 = sha, packageName = "org.medianexus.music", versionCode = 9001, versionName = "0.9.1", signers = ours)

    @Test
    fun the_real_file_passes() = assertNull(Verdict.judge(sound, expected))

    @Test
    fun each_refusal_by_name() {
        val cases = listOf(
            Refusal.NO_CHECKSUM to sound.copy(statedSha256 = null),
            Refusal.NO_CHECKSUM to sound.copy(statedSha256 = "abcd"),
            Refusal.NO_CHECKSUM to sound.copy(statedSha256 = "zz".repeat(32)),
            Refusal.SIZE to sound.copy(size = 99),
            Refusal.SIZE to sound.copy(size = 101),
            // One byte changed: same size, another digest.
            Refusal.CHECKSUM to sound.copy(sha256 = "ac" + "ab".repeat(31)),
            Refusal.UNREADABLE to sound.copy(packageName = null, versionCode = null),
            Refusal.OTHER_PACKAGE to sound.copy(packageName = "org.example.other"),
            Refusal.SAME_VERSION to sound.copy(versionCode = 9000, versionName = "0.9.0"),
            Refusal.LOWER_VERSION to sound.copy(versionCode = 25, versionName = "0.8.0-test10"),
            Refusal.NOT_THE_OFFER to sound.copy(versionCode = 9002, versionName = "0.9.2"),
            Refusal.NOT_THE_OFFER to sound.copy(versionName = "0.9.1-other"),
            Refusal.OTHER_SIGNER to sound.copy(signers = setOf("22".repeat(32))),
            Refusal.OTHER_SIGNER to sound.copy(signers = ours + "22".repeat(32)),
            Refusal.OTHER_SIGNER to sound.copy(signers = null),
            Refusal.OTHER_SIGNER to sound.copy(signers = emptySet()),
        )
        for ((refusal, facts) in cases) assertEquals(facts.toString(), refusal, Verdict.judge(facts, expected))
        // A running app whose own certificates could not be read refuses everything.
        assertEquals(Refusal.OTHER_SIGNER, Verdict.judge(sound, expected.copy(signers = emptySet())))
    }

    @Test
    fun a_stated_digest_in_capitals_is_the_same_digest() =
        assertNull(Verdict.judge(sound.copy(statedSha256 = sha.uppercase()), expected))
}
