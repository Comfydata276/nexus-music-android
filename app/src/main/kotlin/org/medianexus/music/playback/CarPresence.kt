package org.medianexus.music.playback

import android.content.Context
import android.os.SystemClock
import androidx.car.app.connection.CarConnection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the phone is in the car, for one-host linking (design D2 4.9). Made only with the
 * app's switch on; with it off nothing about the car is observed.
 *
 * Android Auto's own connection state decides, connected and gone alike: the car library's
 * [CarConnection], type projection. Until it has answered once since the process started, an
 * Android Auto controller connected to the media session counts as the car; after its first
 * answer the controllers are not consulted, so one left bound after projection ends does not
 * keep the phone in the car. A Bluetooth stereo or a headset is not the car.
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

    /** The car library's answer: [CarConnection.CONNECTION_TYPE_PROJECTION] is the car. */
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
        val connected = answer?.let { it == CarConnection.CONNECTION_TYPE_PROJECTION } ?: controllers.isNotEmpty()
        val before = seen.value
        if (connected != before.connected) seen.value = Seen(connected, clock(), before.changes + 1)
    }

    /** Listens to Android Auto for the life of the process. On the main thread. */
    fun listen(context: Context) {
        CarConnection(context.applicationContext).type.observeForever { answered(it) }
    }
}
