package org.medianexus.music

import android.database.sqlite.SQLiteDatabase
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.robolectric.util.ReflectionHelpers

/**
 * Closes every SQLite database still open when a test ends, after its own `@After`: the app's
 * Media3 database (the kept songs' index, the downloads), made by an [App] a test starts and
 * never closed by it, since in the app it lasts as long as the process. Says on the test's
 * error output which it closed.
 *
 * Left open, a database is closed by the garbage collector during some later test (see
 * `robolectric.properties`: that once killed the test JVM).
 */
class DatabasesClosed : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            try {
                base.evaluate()
            } finally {
                val left = closeAll()
                if (left.isNotEmpty()) System.err.println("databases left open, closed: ${description.methodName}: $left")
            }
        }
    }

    companion object {
        /** Closes the databases open now; says which they were. */
        fun closeAll(): List<String> {
            val open = ReflectionHelpers.callStaticMethod<ArrayList<SQLiteDatabase>>(SQLiteDatabase::class.java, "getActiveDatabases")
            return open.filter { it.isOpen }.map { db ->
                val name = db.path.substringAfterLast('/')
                // One close for each reference still held (a cursor left open holds one).
                repeat(MOST_REFERENCES) { if (db.isOpen) runCatching { db.close() } }
                name
            }
        }

        private const val MOST_REFERENCES = 16
    }
}
