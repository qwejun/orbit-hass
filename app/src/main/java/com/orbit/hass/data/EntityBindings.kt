package com.orbit.hass.data

import com.orbit.hass.settings.AppSettings
import com.orbit.hass.settings.SettingsStore

/**
 * Which entity sits in which slot of the five dial pages.
 * Entity ids are optional; [autoBind] fills blanks from whatever HA exposes.
 */
data class EntityBindings(
    val roomName: String = "客厅",
    val lights: List<String?> = listOf(null, null, null, null),
    val climate: String? = null,
    val cover: String? = null,
    val mediaPlayer: String? = null,
    val scenes: List<String?> = listOf(null, null, null),
    val tempSensor: String? = null,
    val humiditySensor: String? = null,
    val pm25Sensor: String? = null,
    val co2Sensor: String? = null,
    val luxSensor: String? = null
) {
    fun withLight(i: Int, id: String?): EntityBindings {
        if (i !in lights.indices) return this
        return copy(lights = lights.toMutableList().also { it[i] = id })
    }

    fun withScene(i: Int, id: String?): EntityBindings {
        if (i !in scenes.indices) return this
        return copy(scenes = scenes.toMutableList().also { it[i] = id })
    }

    companion object {
        fun autoBind(states: List<HassState>, current: EntityBindings): EntityBindings {
            if (states.isEmpty()) return current
            val byDomain = states.groupBy { it.domain }
            val lights = byDomain["light"].orEmpty().sortedWith(
                compareBy<HassState>(
                    { !(it.friendlyName.contains("主") || it.entityId.contains("main")) },
                    { it.friendlyName }
                )
            )
            val scenes = byDomain["scene"].orEmpty().sortedBy { it.friendlyName }

            fun <T> pick(list: List<T?>, index: Int, fallback: T?): T? = list.getOrNull(index) ?: fallback

            val lightIds = lights.map { it.entityId }
            var next = current
            for (i in 0 until 4) {
                if (next.lights.getOrNull(i) == null) {
                    next = next.withLight(i, lightIds.getOrNull(i))
                }
            }
            if (next.climate == null) next = next.copy(climate = byDomain["climate"].orEmpty().firstOrNull()?.entityId)
            if (next.cover == null) next = next.copy(cover = byDomain["cover"].orEmpty().firstOrNull()?.entityId)
            if (next.mediaPlayer == null) next = next.copy(mediaPlayer = byDomain["media_player"].orEmpty().firstOrNull()?.entityId)
            for (i in 0 until 3) {
                if (next.scenes.getOrNull(i) == null) {
                    next = next.withScene(i, scenes.getOrNull(i)?.entityId)
                }
            }

            val sensors = byDomain["sensor"].orEmpty()
            fun sensorByClass(cls: String): String? =
                sensors.firstOrNull { it.attrString("device_class") == cls }?.entityId

            fun sensorByUnitOrId(pred: (HassState) -> Boolean): String? = sensors.firstOrNull(pred)?.entityId

            if (next.tempSensor == null) {
                next = next.copy(tempSensor = sensorByClass("temperature")
                    ?: sensorByUnitOrId { it.entityId.contains("temp") || it.attrString("unit_of_measurement") == "°C" })
            }
            if (next.humiditySensor == null) {
                next = next.copy(humiditySensor = sensorByClass("humidity")
                    ?: sensorByUnitOrId { it.entityId.contains("humid") || it.attrString("unit_of_measurement") == "%" })
            }
            if (next.pm25Sensor == null) {
                next = next.copy(pm25Sensor = sensorByClass("pm25")
                    ?: sensorByUnitOrId { it.entityId.contains("pm25") || it.entityId.contains("pm2_5") })
            }
            if (next.co2Sensor == null) {
                next = next.copy(co2Sensor = sensorByClass("carbon_dioxide")
                    ?: sensorByUnitOrId { it.entityId.contains("co2") || it.entityId.contains("carbon") })
            }
            if (next.luxSensor == null) {
                next = next.copy(luxSensor = sensorByClass("illuminance")
                    ?: sensorByUnitOrId { it.entityId.contains("lux") || it.entityId.contains("illumin") })
            }
            return next
        }
    }
}
