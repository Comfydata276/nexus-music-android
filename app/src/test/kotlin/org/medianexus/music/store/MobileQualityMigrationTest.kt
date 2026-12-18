package org.medianexus.music.store

import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * One-time, crash-safe migration removing "Same as Wi-Fi" (-1) from `Settings.mobileBitrate`.
 */
class MobileQualityMigrationTest {
    @get:Rule val folder = TemporaryFolder()

    private fun jsonMobileBitrate(file: File): Int =
        Json.parseToJsonElement(file.readText()).jsonObject.getValue("mobile_bitrate").jsonPrimitive.int

    @Test
    fun migratesLegacySameAsWifiOnceToCurrentWifiQuality() {
        for (wifi in QUALITIES) {
            val dir = folder.newFolder("legacy-$wifi")
            val path = File(dir, "settings.json")
            path.writeText("""{"bitrate":$wifi,"mobile_bitrate":-1}""")

            val (loaded, damage) = SettingsStore.loadChecked(path)
            assertNull("no damage for wifi=$wifi", damage)
            assertEquals("wifi bitrate kept", wifi, loaded.bitrate)
            assertEquals("mobile migrated to wifi=$wifi", wifi, loaded.mobileBitrate)
            assertEquals("persisted mobile_bitrate on disk", wifi, jsonMobileBitrate(path))
            val backup = SettingsStore.backupOf(path)
            assertTrue("backup written", backup.exists())
            assertEquals("backup has migrated mobile_bitrate", wifi, jsonMobileBitrate(backup))
            assertTrue("no leftover tmp files", dir.list()!!.none { it.endsWith(".tmp") })
        }

        // Pre-mobile-quality file that omitted mobile_bitrate altogether also inherits Wi-Fi once.
        val olderDir = folder.newFolder("pre-mobile")
        val olderPath = File(olderDir, "settings.json")
        olderPath.writeText("""{"bitrate":160}""")
        val (olderLoaded, olderDamage) = SettingsStore.loadChecked(olderPath)
        assertNull(olderDamage)
        assertEquals(160, olderLoaded.bitrate)
        assertEquals(160, olderLoaded.mobileBitrate)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun afterMigrationWifiAndMobileStayIndependentAcrossRestarts() = runTest {
        val dir = folder.newFolder("independent")
        val path = File(dir, "settings.json")
        path.writeText("""{"bitrate":160,"mobile_bitrate":-1}""")

        val io = StandardTestDispatcher(testScheduler)
        val firstScope = TestScope(io)
        val first = SettingsStore.open(path, firstScope, io)
        assertEquals(160, first.value.bitrate)
        assertEquals(160, first.value.mobileBitrate)

        // Changing Wi-Fi later must not move mobile.
        first.update { it.copy(bitrate = 320) }
        firstScope.advanceUntilIdle()
        assertTrue(first.flush())
        assertEquals(320, first.value.bitrate)
        assertEquals(160, first.value.mobileBitrate)
        firstScope.cancel()

        // Re-opening on a second start keeps both independent choices.
        val secondScope = TestScope(io)
        val second = SettingsStore.open(path, secondScope, io)
        assertEquals(320, second.value.bitrate)
        assertEquals(160, second.value.mobileBitrate)

        // Changing mobile later must not move Wi-Fi.
        second.update { it.copy(mobileBitrate = 96) }
        secondScope.advanceUntilIdle()
        assertTrue(second.flush())
        assertEquals(320, second.value.bitrate)
        assertEquals(96, second.value.mobileBitrate)
        secondScope.cancel()

        val (third, damage) = SettingsStore.loadChecked(path)
        assertNull(damage)
        assertEquals(320, third.bitrate)
        assertEquals(96, third.mobileBitrate)
    }

    @Test
    fun explicitMobileChoiceIsLeftUntouched() {
        val pairs = listOf(0 to 96, 320 to 160, 160 to 0, 96 to 320, 160 to 160)
        for ((wifi, mobile) in pairs) {
            val path = File(folder.newFolder("explicit-$wifi-$mobile"), "settings.json")
            path.writeText("""{"bitrate":$wifi,"mobile_bitrate":$mobile}""")
            val (loaded, damage) = SettingsStore.loadChecked(path)
            assertNull(damage)
            assertEquals(wifi, loaded.bitrate)
            assertEquals(mobile, loaded.mobileBitrate)
            assertEquals(mobile, jsonMobileBitrate(path))
        }
    }

    @Test
    fun newInstallStartsWithMobileEqualToWifiDefault() {
        val path = File(folder.newFolder("fresh"), "settings.json")
        assertFalse(path.exists())
        val (loaded, damage) = SettingsStore.loadChecked(path)
        assertNull(damage)
        assertEquals(0, loaded.bitrate)
        assertEquals(loaded.bitrate, loaded.mobileBitrate)
        assertTrue(loaded.mobileBitrate in QUALITIES)
        assertEquals(Settings().bitrate, Settings().mobileBitrate)
    }

    @Test
    fun crashHalfWayAndBackupRestoreAreSafeAndIdempotent() {
        // 1. Simulated half-written temp file left by a crash before atomic rename: original file
        //    still holds -1 and the next start migrates cleanly without leaving any new temp file.
        val dir1 = folder.newFolder("crash-tmp")
        val path1 = File(dir1, "settings.json")
        path1.writeText("""{"bitrate":160,"mobile_bitrate":-1}""")
        val staleTmp = File(dir1, "settings.json.stale.tmp").apply { writeText("""{"bitrate":160,"mobile_bit""") }
        val (loaded1, damage1) = SettingsStore.loadChecked(path1)
        assertNull(damage1)
        assertEquals(160, loaded1.bitrate)
        assertEquals(160, loaded1.mobileBitrate)
        assertEquals(160, jsonMobileBitrate(path1))
        assertEquals(listOf(staleTmp.name), dir1.list()!!.filter { it.endsWith(".tmp") })

        // 2. Simulated crash between writing settings.json and backup, then settings.json damaged:
        //    backup still had -1; restoring from backup migrates cleanly to backup's Wi-Fi bitrate.
        val dir2 = folder.newFolder("crash-backup")
        val path2 = File(dir2, "settings.json")
        val backup2 = SettingsStore.backupOf(path2)
        path2.writeText("{cut-short")
        backup2.writeText("""{"bitrate":320,"mobile_bitrate":-1}""")
        val (loaded2, damage2) = SettingsStore.loadChecked(path2)
        assertEquals(SettingsDamage.UsedBackup, damage2)
        assertEquals(320, loaded2.bitrate)
        assertEquals(320, loaded2.mobileBitrate)
        assertEquals(320, jsonMobileBitrate(path2))
        assertEquals(320, jsonMobileBitrate(backup2))

        // 3. Re-running loadChecked after an explicit change never overwrites it.
        assertTrue(SettingsStore.save(path2, loaded2.copy(bitrate = 96, mobileBitrate = 320)))
        val (loaded3, damage3) = SettingsStore.loadChecked(path2)
        assertNull(damage3)
        assertEquals(96, loaded3.bitrate)
        assertEquals(320, loaded3.mobileBitrate)
    }

    @Test
    fun olderBuildReadsAValidChoiceAfterMigrationAndNewInstall() {
        val olderValidChoices = listOf(-1) + QUALITIES

        // Migrated from Same as Wi-Fi with Normal (160)
        val migratedPath = File(folder.newFolder("downgrade-migrated"), "settings.json")
        migratedPath.writeText("""{"bitrate":160,"mobile_bitrate":-1}""")
        SettingsStore.loadChecked(migratedPath)
        val migratedOnDisk = jsonMobileBitrate(migratedPath)
        assertEquals(160, migratedOnDisk)
        assertTrue(migratedOnDisk in olderValidChoices)

        // Migrated from Same as Wi-Fi with Lossless (0)
        val losslessPath = File(folder.newFolder("downgrade-lossless"), "settings.json")
        losslessPath.writeText("""{"bitrate":0,"mobile_bitrate":-1}""")
        SettingsStore.loadChecked(losslessPath)
        val losslessOnDisk = jsonMobileBitrate(losslessPath)
        assertEquals(0, losslessOnDisk)
        assertTrue(losslessOnDisk in olderValidChoices)

        // Saved from a fresh install
        val freshPath = File(folder.newFolder("downgrade-fresh"), "settings.json")
        assertTrue(SettingsStore.save(freshPath, Settings()))
        val freshOnDisk = jsonMobileBitrate(freshPath)
        assertEquals(0, freshOnDisk)
        assertTrue(freshOnDisk in olderValidChoices)
    }
}
