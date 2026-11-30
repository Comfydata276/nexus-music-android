package org.medianexus.music.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import java.util.concurrent.Executors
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
internal class CarPresence(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    /** `changes` counts every change since the process started, so one that came and went
     *  between two of the link's turns is not lost. */
    data class Seen(val connected: Boolean, val atMs: Long, val changes: Long)

    private val lock = Any()
    private var answer: Int? = null
    private val controllers = HashSet<Any>()
    private val seen = MutableStateFlow(Seen(false, 0, 0))
    val state: StateFlow<Seen> = seen.asStateFlow()

    /** Android Auto's answer: [PROJECTION] is the car. */
    fun answered(type: Int) = synchronized(lock) {
        answer = type
        settle()
    }

    /** An Android Auto controller connected to, or gone from, the media session. */
    fun controller(key: Any, connected: Boolean) = synchronized(lock) {
        if (connected) controllers += key else controllers -= key
        settle()
    }

    /** The media session is gone, and every controller with it. */
    fun controllersGone() = synchronized(lock) {
        controllers.clear()
        settle()
    }

    private fun settle() {
        val connected = answer?.let { it == PROJECTION } ?: controllers.isNotEmpty()
        val before = seen.value
        if (connected != before.connected) seen.value = Seen(connected, clock(), before.changes + 1)
    }

    /**
     * Listens to Android Auto for the life of the process: asks at once, and again each time
     * it says the connection changed. As the car library does (`CarConnection`, 1.7.0), but
     * not with the library: it keeps its answer's cursor open, which holds Android Auto's
     * process as a stable provider, and Android kills this app when that process dies. Here
     * each answer is read through an unstable client and closed at once.
     */
    fun listen(context: Context) {
        val app = context.applicationContext
        val asking = Executors.newSingleThreadExecutor { Thread(it, "car-connection").apply { isDaemon = true } }
        val ask = Runnable { answered(read(app)) }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = asking.execute(ask)
        }
        val filter = IntentFilter(ACTION_UPDATED)
        // Android Auto is another app: its broadcast must be let in.
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        else app.registerReceiver(receiver, filter)
        asking.execute(ask)
    }

    companion object {
        /** The car library's values (`CarConnection.CONNECTION_TYPE_*`). */
        const val NOT_CONNECTED = 0
        const val NATIVE = 1
        const val PROJECTION = 2

        private const val AUTHORITY = "androidx.car.app.connection"
        private const val COLUMN = "CarConnectionState"
        private const val ACTION_UPDATED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"

        /** Android Auto's answer now. No Android Auto, no answer, or an answer that can't be
         *  read: not connected, as the car library takes it. */
        fun read(context: Context): Int {
            val client = try {
                context.contentResolver.acquireUnstableContentProviderClient(AUTHORITY)
            } catch (_: RuntimeException) {
                null
            } ?: return NOT_CONNECTED
            return try {
                client.query(Uri.Builder().scheme("content").authority(AUTHORITY).build(), arrayOf(COLUMN), null, null, null)?.use { row ->
                    val column = row.getColumnIndex(COLUMN)
                    if (column < 0 || !row.moveToNext()) NOT_CONNECTED else row.getInt(column)
                } ?: NOT_CONNECTED
            } catch (_: Exception) {
                NOT_CONNECTED
            } finally {
                client.close()
            }
        }
    }
}
