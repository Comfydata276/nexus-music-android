package org.medianexus.music

import androidx.media3.database.StandaloneDatabaseProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.SQLiteMode
import org.robolectric.config.ConfigurationRegistry

/** What keeps the JVM suite's SQLite from killing the test JVM (P31). */
@RunWith(RobolectricTestRunner::class)
class DatabasesClosedTest {
    @Test
    fun everyTestHasTheOneSqlite() {
        assertEquals(SQLiteMode.Mode.LEGACY, ConfigurationRegistry.get(SQLiteMode.Mode::class.java))
    }

    @Test
    fun noTestChoosesItsOwnSqlite() {
        val tests = File("src/test/kotlin")
        assertTrue("run from the app's folder: ${File(".").absolutePath}", tests.isDirectory)
        val choosing = (tests.walk() + File("src/testDebug/kotlin").walk()).filter { it.extension == "kt" && it.name != "DatabasesClosedTest.kt" && "SQLiteMode(" in it.readText() }.map { it.name }.toList()
        assertEquals("tests choosing their own SQLite (see robolectric.properties)", emptyList<String>(), choosing)
    }

    @Test
    fun aDatabaseLeftOpenIsClosed() {
        val app = RuntimeEnvironment.getApplication()
        val left = StandaloneDatabaseProvider(app).writableDatabase
        val heldTwice = StandaloneDatabaseProvider(app).readableDatabase.also { it.acquireReference() }
        assertEquals(2, DatabasesClosed.closeAll().size)
        assertFalse(left.isOpen)
        assertFalse(heldTwice.isOpen)
        assertEquals(emptyList<String>(), DatabasesClosed.closeAll())
    }
}
