package org.medianexus.music.nexus

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** Precomputed C15 decisions. The ordinal order is shared with the native phone adapter. */
internal class LinkRouting private constructor(
    val steering: Boolean,
    val displayedPlaying: Boolean,
    private val token: Long,
    private val stale: Boolean,
    internal val target: Long?,
    private val view: Long?,
    private val actions: JsonArray,
) {
    enum class Origin {
        APP, NOTIFICATION, SYSTEM, HEADSET, AUTHORIZED_CONTROLLER, COLD_RECEIVER,
        OWN_DEVICE, HOSTED_JAM_GUEST, UNTRUSTED, LOCAL_MAY_PLAY,
    }
    enum class Input { PLAY, PAUSE, TOGGLE, NEXT, PREVIOUS, START, RESUME_PROBE, SEEK, VOLUME, REMOVE, JUMP, MOVE, CLEAR, SHUFFLE, REPEAT }
    enum class Action { EXISTING, REMOTE, REMOTE_START, TAKE_OVER, IGNORE, TAKE_OVER_AND_COUNT_FALLBACK, LOCAL_CONTROL }

    data class Decision internal constructor(
        val action: Action,
        val origin: Origin,
        val input: Input,
        val target: Long?,
        val view: Long?,
        internal val token: Long,
        internal val stale: Boolean,
    )

    fun decide(origin: Origin, input: Input): Decision {
        val row = actions.getOrNull(origin.ordinal) as? JsonArray
        val code = (row?.getOrNull(input.ordinal) as? JsonPrimitive)?.intOrNull
        val action = code?.let(Action.entries::getOrNull) ?: Action.IGNORE
        return Decision(action, origin, input, target, view, token, stale)
    }

    companion object {
        fun read(wire: JsonObject, live: Boolean, view: Long?): LinkRouting? {
            val base = wire["routing"] as? JsonObject ?: return null
            val actions = wire[if (live) "route_actions" else "stale_route_actions"] as? JsonArray ?: return null
            val token = (wire["route_handle"] as? JsonPrimitive)?.longOrNull ?: return null
            val target = (wire["route_target"] as? JsonPrimitive)?.longOrNull
            val steering = (base["steering"] as? JsonPrimitive)?.booleanOrNull == true
            val playing = live && (base["displayed_playing"] as? JsonPrimitive)?.booleanOrNull == true
            return LinkRouting(steering, playing, token, !live, target, view, actions)
        }
    }
}
