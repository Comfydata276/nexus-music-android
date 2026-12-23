package org.medianexus.music.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the phone is in the car, for one-host linking (design D2 4.9). Made only with the
 * app's switch on; with it off nothing about the car is observed.
 *
 * Android Auto's own connection state decides, connected and gone alike: what the car
 * library's `CarConnection` reads (type projection), read here the same way. Until it has
 * answered once since the process started, an Android Auto controller connected to the media
 * session counts as the car; after its first answer the controllers are not consulted, so one
 * left bound after projection ends does not keep the phone in the car. A Bluetooth stereo or a
 * headset is not the car.
 *
 * Each change is passed on raw, with when it happened: core counts the five seconds of a
 * disconnect, and nothing here does.
 */
internal class CarPresence(
    /** A read failed though Android Auto has answered before (a phone without it says nothing). */
    private val unread: () -> Unit = {},
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    /** `changes` counts every change since the process started, so one that came and went
     *  between two of the link's turns is not lost. */
    data class Seen(val connected: Boolean, val atMs: Long, val changes: Long)

    /** Coherent snapshot for swipe-away car protection (updated atomically under [lock]). */
    data class Protection(
        val connected: Boolean,
        val unreadableWithController: Boolean,
        val awaitingConnectRead: Boolean,
        // Seen.changes at a provider-confirmed projection or a fully witnessed departure.
        // A controller fallback by itself supplies neither.
        val projection: Long? = null,
        val departure: Long? = null,
    ) {
        val confirmed: Boolean get() = connected || unreadableWithController
        val inCharge: Boolean get() = confirmed || awaitingConnectRead
    }

    private val lock = Any()
    private var answer: Int? = null
    private var connectEdge = 0L
    private var resolvedEdge = 0L
    private val controllers = HashSet<Any>()
    private val seen = MutableStateFlow(Seen(false, 0, 0))
    val state: StateFlow<Seen> = seen.asStateFlow()
    private val protect = MutableStateFlow(Protection(false, false, false))
    val protection: StateFlow<Protection> = protect.asStateFlow()
    private val firstRead = MutableStateFlow(false)
    /** True once the initial read of Android Auto's provider has finished (whatever its outcome). */
    val settled: StateFlow<Boolean> = firstRead.asStateFlow()

    /** Recap distinguishes absence of evidence from an answer of no connection. */
    fun recordedConnection(): Boolean? = synchronized(lock) {
        answer?.let { it == PROJECTION } ?: true.takeIf { controllers.isNotEmpty() }
    }

    /** Android Auto's answer: [PROJECTION] is the car. */
    fun answered(type: Int) = synchronized(lock) {
        answer = type
        settle()
    }

    /** An Android Auto controller connected to, or gone from, the media session. Android Auto
     *  is asked again: a controller coming or going is a sign its state may have changed. */
    fun controller(key: Any, connected: Boolean) {
        synchronized(lock) {
            if (connected) {
                controllers += key
                if (ask != null) connectEdge++
            } else {
                controllers -= key
            }
            settle()
        }
        ask?.invoke()
    }

    /** The media session is gone, and every controller with it. */
    fun controllersGone() = synchronized(lock) {
        controllers.clear()
        resolvedEdge = connectEdge
        settle()
    }

    /** Asks Android Auto now, off the caller's thread, once [listen] has started. */
    @Volatile private var ask: (() -> Unit)? = null
    private var failures = 0
    private var retry: java.util.concurrent.Future<*>? = null

    /** One read's outcome. Only a row actually read is an answer: a read that fails (no
     *  provider, an error, no row) is not "not connected", and leaves the controllers deciding
     *  (review of P24, MUST); it changes nothing. Then the next read is planned: every five
     *  seconds while in the car (Android Auto may die, or its broadcast be held back from a
     *  cached app, so "in the car" must not go stale), every thirty while an Android Auto
     *  controller is bound out of the car, a few seconds after a failed read (twice), and
     *  otherwise none. */
    private fun asked(value: Int?, startedAt: Long, later: (Long, Runnable) -> java.util.concurrent.Future<*>, again: Runnable) = synchronized(lock) {
        retry?.cancel(false)
        retry = null
        if (startedAt > resolvedEdge) resolvedEdge = startedAt
        if (value != null) {
            failures = 0
            answer = value
        } else {
            failures++
        }
        settle()
        val next = when {
            seen.value.connected -> IN_CAR_BEAT_MILLIS
            controllers.isNotEmpty() -> CONTROLLER_BEAT_MILLIS
            value == null && failures <= RETRIES -> RETRY_MILLIS
            else -> null
        }
        retry = next?.let { later(it, again) }
        reads++
        firstRead.value = true
    }

    /** Reads whose outcome has been taken, and the next planned (for the tests). */
    @Volatile internal var reads = 0
        private set

    private fun settle() {
        val connected = answer?.let { it == PROJECTION } ?: controllers.isNotEmpty()
        val before = seen.value
        if (connected != before.connected) seen.value = Seen(connected, clock(), before.changes + 1)
        protect.value = Protection(
            connected = connected,
            unreadableWithController = failures > 0 && controllers.isNotEmpty(),
            awaitingConnectRead = ask != null && resolvedEdge < connectEdge,
            projection = seen.value.changes.takeIf { answer == PROJECTION },
            departure = seen.value.changes.takeIf {
                answer == NOT_CONNECTED && failures == 0 && controllers.isEmpty() && resolvedEdge == connectEdge
            },
        )
    }

    /**
     * Listens to Android Auto for the life of the process: asks at once, and again each time
     * it says the connection changed. As the car library does (`CarConnection`, 1.7.0), but
     * not with the library: it keeps its answer's cursor open, which holds Android Auto's
     * process as a stable provider, and Android kills this app when that process dies. Here
     * each answer is read through an unstable client and closed at once.
     */
    fun listen(context: Context) = listen(context, null)

    /** As [listen]; `plan`, for the tests, is handed each later ask (the beat, a retry) with
     *  its delay instead of it being scheduled, so a test sees the delay and runs the ask
     *  itself rather than wait it out. */
    @androidx.annotation.VisibleForTesting
    internal fun listen(context: Context, plan: ((Long, Runnable) -> java.util.concurrent.Future<*>)?) {
        val app = context.applicationContext
        val asking: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { Thread(it, "car-connection").apply { isDaemon = true } }
        val later: (Long, Runnable) -> java.util.concurrent.Future<*> = plan ?: { delay, task -> asking.schedule(task, delay, TimeUnit.MILLISECONDS) }
        lateinit var once: Runnable
        once = Runnable {
            val startedAt = synchronized(lock) { connectEdge }
            val value = read(app)
            asked(value, startedAt, later, once)
            // Told last, the next read planned already: the telling can't hold up the asking.
            if (value == null && synchronized(lock) { answer } != null) unread()
        }
        ask = { asking.execute(once) }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = asking.execute(once)
        }
        // Android Auto is another app: its broadcast must be let in.
        androidx.core.content.ContextCompat.registerReceiver(app, receiver, IntentFilter(ACTION_UPDATED), androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        asking.execute(once)
    }

    /** What asking Android Auto's provider gave. */
    sealed interface Reading {
        /** Its state (one of [NOT_CONNECTED], [NATIVE], [PROJECTION]). */
        data class Answer(val state: Int) : Reading
        /** Android Auto is not installed and no trusted provider is present. */
        data object Absent : Reading
        /** Android Auto is here, and its answer could not be had: an error, a null cursor,
         *  no such column, no row. Never taken as "not connected" (review of P41, M2). */
        data object Unreadable : Reading
    }

    companion object {
        /** The car library's values (`CarConnection.CONNECTION_TYPE_*`). */
        const val NOT_CONNECTED = 0
        const val NATIVE = 1
        const val PROJECTION = 2

        private const val AUTHORITY = "androidx.car.app.connection"
        private const val COLUMN = "CarConnectionState"
        private const val ACTION_UPDATED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"
        private const val RETRIES = 2
        private const val RETRY_MILLIS = 3_000L
        /** As often as core's car lease is renewed while sounding (4.9). */
        private const val IN_CAR_BEAT_MILLIS = 5_000L
        private const val CONTROLLER_BEAT_MILLIS = 30_000L

        /** Android Auto's own package. */
        const val ANDROID_AUTO = "com.google.android.projection.gearhead"

        /** Who may answer: Android Auto, and in a debug build the rig's stand-in. */
        fun owners(): Set<String> = setOfNotNull(ANDROID_AUTO, DebugHosts.carStandIn())

        /** A controller that counts as the car before Android Auto's first answer: Android
         *  Auto's own, not Android Automotive's media centre or any other (4.9; the lead's
         *  ruling that Automotive is not "in the car"). */
        fun isAndroidAuto(packageName: String?): Boolean = packageName != null && packageName in owners()

        /** Android Auto's answer now, or null when it could not be read: no Android Auto, a
         *  provider of that name that is not Android Auto's (any app can declare the authority),
         *  an error, a null cursor, no such column, no row. */
        fun read(context: Context, owners: Set<String> = owners()): Int? = (ask(context, owners) as? Reading.Answer)?.state

        /** Asks Android Auto's provider (blocking: a call into another app; give it a thread
         *  of its own and a deadline). */
        fun ask(context: Context, owners: Set<String> = owners()): Reading {
            val owner = try {
                context.packageManager.resolveContentProvider(AUTHORITY, 0)?.packageName
            } catch (_: RuntimeException) {
                return Reading.Unreadable
            }
            if (owner == null || owner !in owners) {
                val installed = try {
                    owners.any { name ->
                        try {
                            @Suppress("DEPRECATION") context.packageManager.getApplicationInfo(name, 0)
                            true
                        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                            false
                        }
                    }
                } catch (_: RuntimeException) {
                    return Reading.Unreadable
                }
                return if (installed) Reading.Unreadable else Reading.Absent
            }
            val client = try {
                context.contentResolver.acquireUnstableContentProviderClient(AUTHORITY)
            } catch (_: RuntimeException) {
                null
            } ?: return Reading.Unreadable
            return try {
                client.query(Uri.Builder().scheme("content").authority(AUTHORITY).build(), arrayOf(COLUMN), null, null, null)?.use { row ->
                    val column = row.getColumnIndex(COLUMN)
                    if (column < 0 || !row.moveToNext() || row.getType(column) != android.database.Cursor.FIELD_TYPE_INTEGER) Reading.Unreadable
                    else when (val state = row.getLong(column)) {
                        NOT_CONNECTED.toLong(), NATIVE.toLong(), PROJECTION.toLong() -> Reading.Answer(state.toInt())
                        else -> Reading.Unreadable
                    }
                } ?: Reading.Unreadable
            } catch (_: Exception) {
                Reading.Unreadable
            } finally {
                client.close()
            }
        }
    }
}
