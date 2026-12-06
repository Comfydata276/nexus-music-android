package org.medianexus.music.nexus

import java.io.File

/**
 * The times the tests of "what never waits for the backend" (docs/backend-design.md, 5.3)
 * took, and what they are held to.
 *
 * Every run writes what it measured to `build/nexus-times/<tag>.tsv` (tag: the system property
 * `nexus.times`, or "run"): one line per test, case and step, in milliseconds. The numbers
 * measured on the app as released (experiment E13a) are kept in the test resources,
 * `nexus/released-times.tsv`; each later run is held to them (see [held]).
 */
object Times {
    private val tag: String = System.getProperty("nexus.times") ?: "run"

    private val file: File by lazy {
        File(System.getProperty("user.dir"), "build/nexus-times/$tag.tsv").apply { parentFile!!.mkdirs() }
    }

    /** This run's own lines carry the process's number, so a run is told from those before it. */
    private val run: Long = ProcessHandle.current().pid()

    /** Writes down a step's time (its [Lap.millis]; the wall's time, the wait for a processor
     *  and the garbage collector's pauses follow the process's number, for reading only). */
    @Synchronized
    fun record(test: String, case: String, step: String, lap: Lap) {
        fun ms(value: Double) = "%.1f".format(java.util.Locale.ROOT, value)
        file.appendText("$test\t$case\t$step\t${ms(lap.millis)}\t$run\t${ms(lap.wall)}\t${ms(lap.queued)}\t${ms(lap.paused)}\n")
    }

    /**
     * **The machine's load, measured in the same step (PL1).** The nanoseconds the calling thread
     * has spent so far ready to run but waiting for a processor, as Linux counts them
     * (`/proc/thread-self/schedstat`, its second field); null where the system does not say.
     *
     * A step is timed as the wall's time less what the main thread spent so waiting during it
     * ([Stopwatch]). That takes out a busy machine (other test processes side by side, an
     * emulator, a build in the other lane), and nothing else: a thread that sleeps, blocks on a
     * lock, waits for another thread or for an answer is not waiting for a processor, so a real
     * wait is counted in full, as before. (It does not take out the load on other threads whose
     * work a step waits for: the limits below still hold that.)
     */
    fun queuedNanos(): Long? = try {
        File("/proc/thread-self/schedstat").readText().trim().split(' ')[1].toLong()
    } catch (e: Exception) {
        null
    }

    /**
     * **The test process's own pauses, measured in the same step (PL4).** The milliseconds every
     * thread of this process has so far spent stopped for the garbage collector, as the JVM
     * counts them (its collectors' `collectionTime`; a collector that reports whole concurrent
     * cycles, named "... Cycles", is left out: its threads run beside the app's).
     *
     * While the collector has the process stopped, no thread of it runs, and none is waiting for
     * a processor either: [queuedNanos] does not see it. A test process has a heap of 512 MB and
     * fills it (a full compaction of 114 ms was seen in one full run, and stops of 60 to 90 ms
     * are common). It is the test process's housekeeping, not a wait in the app, and is left out
     * as the machine's load is. (It was not what slowed the steps that missed their limits in
     * gates: those were files being synced on the shared disk, see app/build.gradle.kts.) A sleep
     * is no collection and is counted in full; a collection that happens during a real wait is
     * taken out of it.
     */
    fun pausedMillis(): Long = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()
        .filter { !it.name.endsWith("Cycles") }
        .sumOf { it.collectionTime.coerceAtLeast(0L) }

    /** A step's time: the wall's, and the parts of it the timing thread spent waiting for a
     *  processor and the process stopped for the garbage collector (0 where not known). */
    class Lap(val wall: Double, val queued: Double, val paused: Double = 0.0) {
        val millis: Double get() = (wall - queued - paused).coerceAtLeast(0.0)
        override fun toString() = "%.0f ms (%.0f on the wall, %.0f of it waiting for a processor, %.0f stopped for the garbage collector)".format(java.util.Locale.ROOT, millis, wall, queued, paused)
    }

    /** Times what runs on this thread between its making and [stop]. */
    class Stopwatch {
        private val began = System.nanoTime()
        private val queued = queuedNanos()
        private val paused = pausedMillis()

        fun stop(): Lap {
            val wall = System.nanoTime() - began
            val waited = queued?.let { before -> queuedNanos()?.let { it - before } } ?: 0L
            val stopped = (pausedMillis() - paused) * 1_000_000L
            val queuedPart = waited.coerceIn(0L, wall)
            return Lap(wall / 1e6, queuedPart / 1e6, stopped.coerceIn(0L, wall - queuedPart) / 1e6)
        }
    }

    /**
     * **What a slow step was waiting on (PL4).** From `after` milliseconds into a step and every
     * 200 ms after until [stop], what the process's threads were doing: each thread whose stack
     * passes through the app, OkHttp, the stand-in server or a file, or that is blocked on a lock,
     * with its state and top frames. A step over its limit says it in the test's output, so the
     * next miss on a busy machine comes with what was in the way, not only a number.
     */
    class Lookout(after: Long) {
        private val seen = java.util.Collections.synchronizedList(ArrayList<String>())
        private val began = System.nanoTime()
        private val thread = Thread {
            try {
                Thread.sleep(after)
                while (true) {
                    seen += snapshot((System.nanoTime() - began) / 1_000_000)
                    Thread.sleep(200)
                }
            } catch (e: InterruptedException) {
            }
        }.apply { isDaemon = true; name = "times-lookout"; start() }

        /** Stops looking; what was seen, the same picture twice in a row given once. */
        fun stop(): List<String> {
            thread.interrupt()
            thread.join()
            return synchronized(seen) { seen.filterIndexed { i, it -> i == 0 || it.substringAfter('\n') != seen[i - 1].substringAfter('\n') } }
        }

        private fun snapshot(at: Long): String {
            val lines = Thread.getAllStackTraces().entries
                .filter { (t, frames) -> t !== Thread.currentThread() && frames.isNotEmpty() && interesting(t, frames) }
                .sortedBy { it.key.name }
                .map { (t, frames) -> "  ${t.name} [${t.state}]: " + frames.take(7).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } }
            return "at $at ms:\n" + lines.joinToString("\n")
        }

        private fun interesting(t: Thread, frames: Array<StackTraceElement>): Boolean {
            if (t.state == Thread.State.BLOCKED) return true
            val top = frames.take(12).joinToString(" ") { it.className + "." + it.methodName }
            val idle = listOf("ThreadPoolExecutor.getTask", "LockSupport.parkNanos", "TaskRunner", "DefaultExecutor.run", "CoroutineScheduler\$Worker.park", "EPoll", "Object.wait", "ServerSocket", "SelectorImpl", "times-lookout")
            val app = listOf("medianexus", "okhttp3", "mockwebserver", "FileDescriptor.sync", "FileChannel", "FileOutputStream", "RandomAccessFile", "sqlite", "SQLite")
            return app.any { it in top } && !(t.state != Thread.State.RUNNABLE && idle.any { it in frames.take(3).joinToString(" ") { f -> f.className + "." + f.methodName } })
        }
    }

    /** What this run has taken for `step` of `test` so far, in every case but the warm-up. */
    @Synchronized
    fun thisRun(test: String, step: String): List<Double> = file.readLines()
        .map { it.split('\t') }
        .filter { it.size >= 5 && it[4] == run.toString() && it[0] == test && it[2] == step && it[1] != "WARM_UP" }
        .map { it[3].toDouble() }

    /**
     * What the app as released took for each test and step: the median of its samples across
     * every way the backend was broken and every run, the first case (WARM_UP, the first pass in
     * a fresh process) left out. Null before E13a's numbers were kept.
     */
    val released: Map<Pair<String, String>, Double>? by lazy {
        val stream = Times::class.java.getResourceAsStream("/nexus/released-times.tsv") ?: return@lazy null
        stream.bufferedReader().readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.split('\t') }
            .filter { it[1] != "WARM_UP" }
            .groupBy({ it[0] to it[2] }, { it[3].toDouble() })
            .mapValues { (_, all) -> middle(all) }
    }

    /**
     * **The alarm, for a run.** A dependency on the backend's client would slow a step in every
     * case in which the client is held, not in one: so the median of a step across the cases of
     * a run (once three are in) is held to the released app's median and 300 ms. A wait of 400
     * ms in an entry point is over it (`TimesTest`, and the suite's own
     * `aWaitOfFourHundredMillisecondsInAnEntryPointIsCaught`). Every one of the released app's
     * own samples is within its median and 300 ms, the farthest by 161 ms.
     */
    const val MORE_MILLIS = 300.0

    /**
     * **The backstop, for one case:** the released median and one second. One case alone can be
     * slowed by the machine (the build machine is shared: a step that takes 20 ms has taken 444
     * once, and a 107 ms one 424, with nothing of the client's in the way: see the report of P1's
     * second round), and anything that waited on the client's own limits (8 seconds and more)
     * is far over it.
     */
    const val ONE_CASE_MORE_MILLIS = 1_000.0

    /** The run's limit for a step: its released median and [MORE_MILLIS]. Null before E13a's
     *  numbers were kept; a step with no released number, once they are, fails. */
    fun held(test: String, step: String): Double? = median(test, step)?.let { it + MORE_MILLIS }

    /** One case's limit for a step: its released median and [ONE_CASE_MORE_MILLIS]. */
    fun heldOneCase(test: String, step: String): Double? = median(test, step)?.let { it + ONE_CASE_MORE_MILLIS }

    private fun median(test: String, step: String): Double? {
        val kept = released ?: return null
        return kept[test to step] ?: throw AssertionError("$test, $step: no number from the released app to hold it to")
    }

    /** Whether `samples` of a step, from the cases of one run, are over the run's limit: their
     *  median, once there are three. */
    fun overRun(test: String, step: String, samples: List<Double>): Boolean {
        val limit = held(test, step) ?: return false
        if (samples.size < 3) return false
        return middle(samples) > limit
    }

    fun middle(values: List<Double>): Double = values.sorted().let { if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2 }
}
