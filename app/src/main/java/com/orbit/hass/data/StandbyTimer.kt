package com.orbit.hass.data

import com.google.gson.JsonElement

/** Monotonic time. HA updates never count as user input. */
class StandbyTimer {
    private var since = 0L
    private var held = false
    fun activity(now: Long, touching: Boolean = false) {
        since = now
        held = touching
    }
    fun due(now: Long, seconds: Int, blocked: Boolean): Boolean {
        if (blocked) since = now
        return !held && seconds > 0 && now - since >= seconds * 1000L
    }
    companion object {
        const val DEFAULT = 60
        private val options = setOf(0, 30, 60, 180, 300)
        fun decode(raw: JsonElement?, fallback: Int = DEFAULT): Int =
            raw?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()?.takeIf { it in options } ?: fallback
    }
}
