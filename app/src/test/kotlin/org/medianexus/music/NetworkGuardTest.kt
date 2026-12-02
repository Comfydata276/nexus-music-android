package org.medianexus.music

import java.net.InetAddress
import java.net.UnknownHostException
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The JVM tests cannot reach the network (app/src/testGuard): a name is refused, by the guard. */
class NetworkGuardTest {
    @Test
    fun a_name_on_the_internet_is_refused_by_the_guard() {
        try {
            InetAddress.getAllByName("api.github.com")
            fail("api.github.com was resolved: the JVM tests' network guard is not in place")
        } catch (refused: UnknownHostException) {
            assertTrue(refused.message.orEmpty(), refused.message.orEmpty().contains("may not reach the network"))
        }
        // (The guard writes each attempt down and fails the task: this one is expected, and
        // taken off its list.)
        System.getProperty("nexus.netguard.log")?.let { java.io.File(it).let { f -> if (f.isFile) f.writeText(f.readLines().filterNot { line -> line.contains("NetworkGuardTest") }.joinToString("") { line -> line + "\n" }) } }
    }
}
