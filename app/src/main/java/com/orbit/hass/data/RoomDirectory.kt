package com.orbit.hass.data

import com.google.gson.JsonObject

data class Room(val id: String, val name: String)
typealias Rooms = Map<String, Room>

// One batch per socket. Keep only the keys needed for room membership, never raw registry entries.
class RoomDirectory(private val nextId: () -> Int, private val send: (String) -> Unit) {
    private val pending = mutableMapOf<Int, String>()
    private val rooms = mutableMapOf<String, Room>()
    private val devices = mutableMapOf<String, String>()
    private val entities = mutableMapOf<String, Pair<String?, String?>>()
    var groups = emptyMap<String, List<String>>()
        private set
    private val watches = mutableSetOf<Int>()
    private val types = listOf("area", "device", "entity")

    private fun request(id: Int, command: String, event: String? = null) {
        send(JsonObject().apply {
            addProperty("id", id)
            addProperty("type", command)
            if (event != null) addProperty("event_type", event)
        }.toString())
    }

    fun start() {
        for (type in types) {
            val id = nextId()
            watches.add(id)
            request(id, "subscribe_events", type + "_registry_updated")
        }
        reload()
    }

    fun isChange(id: Int) = id in watches

    @Synchronized fun reload() {
        pending.clear()
        rooms.clear()
        devices.clear()
        entities.clear()
        for (type in types) {
            val id = nextId()
            pending[id] = type
            request(id, "config/" + type + "_registry/list")
        }
    }

    @Synchronized fun accept(id: Int, obj: JsonObject): Rooms? {
        val type = pending.remove(id) ?: return null
        val rows = obj.get("result")
        if (obj.get("success")?.takeIf { it.isJsonPrimitive }?.asBoolean == true && rows?.isJsonArray == true) {
            for (item in rows.asJsonArray) {
                if (!item.isJsonObject) continue
                fun field(key: String) = item.asJsonObject.get(key)
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.takeIf { it.isNotBlank() }
                val area = field("area_id")
                when (type) {
                    "area" -> if (area != null) rooms[area] = Room(area, field("name") ?: area)
                    "device" -> if (area != null) devices[field("id") ?: continue] = area
                    "entity" -> entities[field("entity_id") ?: continue] = area to field("device_id")
                }
            }
        }
        if (pending.isNotEmpty()) return null
        groups = buildMap {
            val devices = entities.entries.filter { it.value.second != null }.groupBy({ it.value.second!! }, { it.key })
            for (members in devices.values) if (members.size > 1) for (member in members) put(member, members)
        }
        val result = buildMap {
            for ((entity, ref) in entities) {
                val area = ref.first ?: devices[ref.second] ?: continue
                put(entity, rooms[area] ?: continue)
            }
        }
        rooms.clear()
        devices.clear()
        entities.clear()
        return result
    }
}
