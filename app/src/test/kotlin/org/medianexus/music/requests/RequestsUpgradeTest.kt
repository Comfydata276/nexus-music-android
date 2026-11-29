package org.medianexus.music.requests

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RequestsUpgradeTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun startupUnlinksRetiredStoresAndKeepsOneAccountScopedNotice() = runBlocking {
        val files = temporary.newFolder("files")
        val cache = temporary.newFolder("cache")
        val sealed = temporary.newFolder("private")
        fun write(root: File, path: String, text: String = "unreadable fixture") = File(root, path).apply {
            parentFile?.mkdirs()
            writeText(text)
        }

        val deleted = listOf(
            write(files, "accounts/first/requests.on"),
            write(files, "accounts/first/requests.json"),
            write(files, "accounts/first/requests.damaged-before.json"),
            write(files, "accounts/first/.requests.json.old.tmp"),
            write(files, "accounts/first/asked.json", """[{"album":"a","title":"Paper Tides","artist":"Sample Artist","at":17}]"""),
            write(files, "accounts/first/asking.json", """{"wants":[{"state":"Waiting","album":"Saltwater Hours","artist":"Sample Artist"}]}"""),
            write(files, "accounts/first/asking.json.part"),
            write(files, "accounts/first/arrivals.json"),
            write(files, "accounts/first/suggestions.json"),
            write(sealed, "requests/first/lidarr-key.sealed"),
            write(sealed, "requests/another/lidarr-token.sealed"),
            write(sealed, "requests/another/.lidarr-token.sealed.old.tmp"),
            write(cache, "web-covers/image"),
            write(cache, "accounts/first/pages/requests.json"),
        )
        val kept = listOf(
            write(sealed, "nexus-signin.sealed"),
            write(sealed, "nexus-device.sealed"),
            write(files, "accounts/first/nexus-requests-batch-1.json"),
            write(files, "accounts/first/queue.json"),
            write(cache, "accounts/first/pages/library.json"),
        )

        val upgrade = RequestsUpgrade(files, cache, sealed)
        assertTrue(upgrade.run())
        assertTrue(deleted.none(File::exists))
        kept.forEach { assertEquals("unreadable fixture", it.readText()) }
        val notice = upgrade.notices.value.getValue("first")
        assertTrue(notice.contains("Paper Tides"))
        assertTrue(notice.contains("Saltwater Hours"))
        assertFalse(notice.contains("Lidarr"))
        assertFalse(notice.contains("This PC"))
        assertEquals(setOf("first"), upgrade.notices.value.keys)
        assertTrue(upgrade.acknowledge("first"))
        val reopened = RequestsUpgrade(files, cache, sealed)
        assertTrue(reopened.run())
        assertTrue(reopened.notices.value.isEmpty())
    }
    @Test
    fun keepsTheOldBatchPreferenceThroughCleanupAndOnlyChangesTheChosenAccount() = runBlocking {
        val files = temporary.newFolder("files")
        val cache = temporary.newFolder("cache")
        val sealed = temporary.newFolder("private")
        val profile = File(files, "accounts/first").apply { mkdirs() }
        val legacy = File(profile, "requests.json").apply {
            writeText("""{"singles":false,"on":true,"address":"http://old.example"}""")
        }
        val upgrade = RequestsUpgrade(files, cache, sealed)
        assertTrue(upgrade.run())
        assertFalse(legacy.exists())
        assertEquals(mapOf("first" to false), upgrade.batchSingles.value)
        assertFalse(File(sealed, "requests-upgrade.json").readText().contains("old.example"))
        assertTrue(upgrade.setBatchSingles("second", false))
        assertTrue(upgrade.setBatchSingles("first", true))
        val reopened = RequestsUpgrade(files, cache, sealed)
        assertTrue(reopened.run())
        assertEquals(mapOf("first" to true, "second" to false), reopened.batchSingles.value)
    }

    @Test
    fun damagedUpgradeRecordRecoversWithTheDefaultAndFinishesCleanup() = runBlocking {
        val files = temporary.newFolder("files")
        val cache = temporary.newFolder("cache")
        val sealed = temporary.newFolder("private")
        val record = File(sealed, "requests-upgrade.json").apply { writeText("{broken") }
        val legacy = File(sealed, "requests/old").apply {
            parentFile.mkdirs()
            writeText("fixture")
        }

        val upgrade = RequestsUpgrade(files, cache, sealed)
        assertTrue(upgrade.run())
        assertEquals(emptyMap<String, Boolean>(), upgrade.batchSingles.value)
        assertFalse(legacy.exists())
        assertTrue(record.readText().contains(""""complete":true"""))
        assertTrue(upgrade.setBatchSingles("first", false))
        assertEquals(mapOf("first" to false), upgrade.batchSingles.value)
    }

    @Test
    fun aFailedFirstWriteMakesTheDefaultAvailableAndCleanupRetriesAtNextStart() = runBlocking {
        val files = temporary.newFolder("files")
        val cache = temporary.newFolder("cache")
        val sealed = File(temporary.newFolder("private"), "store").apply {
            writeText("fixture")
        }
        val legacy = File(files, "accounts/first/requests.json").apply {
            parentFile.mkdirs()
            writeText("""{"singles":false}""")
        }

        val upgrade = RequestsUpgrade(files, cache, sealed)
        assertFalse(upgrade.run())
        assertEquals(emptyMap<String, Boolean>(), upgrade.batchSingles.value)
        assertTrue(legacy.exists())

        assertTrue(sealed.delete())
        val restarted = RequestsUpgrade(files, cache, sealed)
        assertTrue(restarted.run())
        assertFalse(legacy.exists())
        assertEquals(mapOf("first" to false), restarted.batchSingles.value)
    }
}
