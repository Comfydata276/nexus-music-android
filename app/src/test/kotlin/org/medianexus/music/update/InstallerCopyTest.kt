package org.medianexus.music.update

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** The copy into Android's session hashes what it writes (review of P41, M2). */
class InstallerCopyTest {
    @Test
    fun the_hash_is_of_the_bytes_written() {
        val bytes = ByteArray(200_000) { (it * 31).toByte() }
        val out = ByteArrayOutputStream()
        val sha = Installer.copyHashing(ByteArrayInputStream(bytes), out)
        assertArrayEquals(bytes, out.toByteArray())
        assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, sha)
    }
}
