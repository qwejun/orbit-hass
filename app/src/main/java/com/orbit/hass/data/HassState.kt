package com.orbit.hass.data

import com.google.gson.JsonObject

/**
 * One Home Assistant entity state as returned by /api/states or a state_changed event.
 */
data class HassState(
    val entityId: String,
    val state: String,
    val attributes: JsonObject,
    val updatedAt: Long = System.currentTimeMillis()
) {
    val domain: String get() = entityId.substringBefore('.', "")
    val objectId: String get() = entityId.substringAfter('.', entityId)

    val friendlyName: String
        get() = attributes.get("friendly_name")?.takeIf { it.isJsonPrimitive }?.asString
            ?: objectId.replace('_', ' ')

    fun attrString(key: String): String? {
        val v = attributes.get(key) ?: return null
        return if (v.isJsonPrimitive) v.asString else null
    }

    fun attrNumber(key: String): Double? {
        val v = attributes.get(key) ?: return null
        if (!v.isJsonPrimitive) return null
        val p = v.asJsonPrimitive
        return when {
            p.isNumber -> p.asDouble
            p.isString -> p.asString.toDoubleOrNull()
            else -> null
        }
    }

    fun attrLong(key: String): Long? = attrNumber(key)?.toLong()

    fun attrBool(key: String): Boolean? {
        val v = attributes.get(key) ?: return null
        if (!v.isJsonPrimitive) return null
        val p = v.asJsonPrimitive
        return when {
            p.isBoolean -> p.asBoolean
            p.isString -> p.asString.equals("true", ignoreCase = true) || p.asString.equals("on", ignoreCase = true)
            else -> null
        }
    }

    fun attrList(key: String): List<String> {
        val v = attributes.get(key) ?: return emptyList()
        if (!v.isJsonArray) return emptyList()
        return v.asJsonArray.mapNotNull { if (it.isJsonPrimitive) it.asString else null }
    }

    companion object {
        fun fromJson(o: JsonObject): HassState {
            val id = o.get("entity_id")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            val st = o.get("state")?.let { if (it.isJsonPrimitive) it.asString else it.toString() } ?: "unknown"
            val attrs = if (o.has("attributes") && o.get("attributes").isJsonObject) o.getAsJsonObject("attributes") else JsonObject()
            return HassState(id, st, attrs)
        }
    }
}
