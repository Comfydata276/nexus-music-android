package org.medianexus.music

import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

/**
 * Stops the app's Media3 database owners and closes every SQLite database still open when a test
 * ends, after its own `@After`: the app's Media3 database (the kept songs' index, the downloads),
 * made by an [App] a test starts and never closed by it, since in the app it lasts as long as the
 * process. Says on the test's error output which it closed.
 *
 * Left open, a database is closed by the garbage collector during some later test (see
 * `robolectric.properties`: that once killed the test JVM). Closing it while Media3's cache,
 * download manager or fetch-ahead workers are still alive makes those threads fail on a closed
 * database, so their owners are stopped and joined first.
 */
class DatabasesClosed : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            try {
                base.evaluate()
            } finally {
                stopAppOwners()
                val left = closeAll()
                if (left.isNotEmpty()) System.err.println("databases left open, closed: ${description.methodName}: $left")
            }
        }
    }

    companion object {
        private val MEDIA_WORKERS = setOf(
            "ExoPlayer:SimpleCacheInit",
            "ExoPlayer:DownloadManager",
            "Nexus:FetchAhead",
        )

        /** Stops any [App] graph and its Media3 owners before closing SQLite under them. */
        internal fun stopAppOwners(timeoutMillis: Long = 10_000L) {
            val app = runCatching { RuntimeEnvironment.getApplication() }.getOrNull() as? App
            val graph = app?.let { runCatching { it.graph }.getOrNull() }
            if (graph != null) {
                runCatching { graph.nexus?.stop() }
                runCatching { graph.http.dispatcher.cancelAll() }
                val seen = LinkedHashSet<AccountGraph>()
                graph.accounts.state.value?.let { seen += it }
                // Do not block on graph.scope's own job: some tests attach a PhoneLink running on
                // a StandardTestDispatcher to app.graph.scope whose scheduler is not pumped here.
                graph.scope.cancel()
                runCatching { shadowOf(Looper.getMainLooper()).idle() }
                graph.accounts.state.value?.let { seen += it }
                closeAccounts(seen, timeoutMillis)
                // If Accounts finished publishing a replacement right as graph.scope cancelled,
                // close that account as well.
                graph.accounts.state.value?.takeIf { it !in seen }?.let { late ->
                    closeAccounts(listOf(late), timeoutMillis)
                }
                runCatching { graph.http.connectionPool.evictAll() }
            }
            awaitMediaWorkers(timeoutMillis)
        }

        private fun closeAccounts(accounts: Collection<AccountGraph>, timeoutMillis: Long) {
            val closing = accounts.map { it.close() }
            runCatching { shadowOf(Looper.getMainLooper()).idle() }
            waitIdlingMain(timeoutMillis) {
                closing.all { it.isCompleted } &&
                    accounts.all { it.scope.coroutineContext[Job]?.isCompleted != false }
            }
        }

        /** Waits for any Media3 cache, download-manager or fetch-ahead worker already told to stop
         *  to finish exiting before SQLite is closed. */
        internal fun awaitMediaWorkers(timeoutMillis: Long = 10_000L) {
            val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
            while (true) {
                runCatching { shadowOf(Looper.getMainLooper()).idle() }
                val live = liveMediaWorkers()
                if (live.isEmpty() || System.nanoTime() >= deadline) break
                runCatching { live.first().join(5L) }
            }
        }

        private fun waitIdlingMain(timeoutMillis: Long, done: () -> Boolean) {
            val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
            while (true) {
                runCatching { shadowOf(Looper.getMainLooper()).idle() }
                if (done() || System.nanoTime() >= deadline) break
                Thread.yield()
            }
        }

        private fun liveMediaWorkers(): List<Thread> {
            var group = Thread.currentThread().threadGroup ?: return emptyList()
            while (group.parent != null) group = group.parent
            var size = group.activeCount().coerceAtLeast(16)
            while (true) {
                val threads = arrayOfNulls<Thread>(size * 2)
                val count = group.enumerate(threads, true)
                if (count < threads.size) {
                    return threads.take(count).filterNotNull().filter { it.isAlive && it.name in MEDIA_WORKERS }
                }
                size *= 2
            }
        }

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
