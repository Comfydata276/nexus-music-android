package org.medianexus.music.nexus

import kotlin.math.abs
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Response
import org.medianexus.music.core.Core

/** Time at the two ends of an authenticated round trip. No HTTP Date is read. */
internal class SharingClock(
    private val elapsed: () -> Long,
    private val wall: () -> Long = System::currentTimeMillis,
) {
    data class Moment(val elapsed: Long, val wall: Long)

    data class Sample(val started: Moment, val finished: Moment, val header: String) {
        /** Do not reuse a measurement across a clock step or a monotonic reset. */
        fun report(now: Moment): JsonObject? {
            val roundTrip = finished.elapsed - started.elapsed
            val age = now.elapsed - finished.elapsed
            if (roundTrip < 0 || age < 0 ||
                abs((finished.wall - started.wall) - roundTrip) > 1000 ||
                abs((now.wall - finished.wall) - age) > 1000
            ) return null
            val sample = Core.nexusSharing(buildJsonObject {
                put("step", "clock")
                put("started_ms", started.wall)
                put("finished_ms", finished.wall)
                put("nexus_time", header)
            }) as? JsonObject ?: return null
            return buildJsonObject {
                sample.forEach { (key, value) -> put(key, value) }
                // Round up. Freshness cannot last longer because the clock uses seconds.
                put("age_seconds", age / 1000 + if (age % 1000 == 0L) 0 else 1)
            }
        }
    }

    fun take() = Moment(elapsed(), wall())

    fun sample(started: Moment, response: Response): Sample? {
        val finished = take()
        val header = response.headers("x-nexus-time").singleOrNull() ?: return null
        return Sample(started, finished, header)
    }
}
