package com.orbit.hass.data

/**
 * Which entity sits in which slot of the five dial pages.
 * Entity ids are optional; [autoBind] fills blanks from whatever HA exposes.
 *
 * 温控拆两组（1.3.2）：[climates] 最多 4 台空调，[blankets] 最多 2 张水暖毯。
 * 旧版单槽 [climate] 仅用于读取旧配置，[autoBind] 首次运行时会把它迁进对应分组并清空。
 */
data class EntityBindings(
    val roomName: String = "客厅",
    val lights: List<String?> = listOf(null, null, null, null),
    val climate: String? = null,
    val climates: List<String?> = listOf(null, null, null, null),
    val blankets: List<String?> = listOf(null, null),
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

    fun withClimate(i: Int, id: String?): EntityBindings {
        if (i !in climates.indices) return this
        return copy(climates = climates.toMutableList().also { it[i] = id })
    }

    fun withBlanket(i: Int, id: String?): EntityBindings {
        if (i !in blankets.indices) return this
        return copy(blankets = blankets.toMutableList().also { it[i] = id })
    }

    /** 所有已配置温控实体 id，顺序：空调组 → 水暖毯组 → 遗留单槽；去重。 */
    fun climateIds(): List<String> {
        val out = ArrayList<String>()
        for (id in climates + blankets + listOf(climate)) {
            val v = id?.trim().orEmpty()
            if (v.isNotEmpty() && !out.contains(v)) out.add(v)
        }
        return out
    }

    companion object {
        /** 水暖毯按能力识别：climate 域、没有制冷/送风/除湿模式，且有预设或有 ≥40℃ 量程或只支持 heat/off。 */
        fun isBlanket(st: HassState?): Boolean {
            if (st == null || st.domain != "climate") return false
            val modes = st.attrList("hvac_modes").map { it.lowercase() }
            if (modes.any { it == "cool" || it == "fan_only" || it == "dry" }) return false
            val maxT = st.attrNumber("max_temp") ?: 0.0
            if (maxT >= 40.0) return true
            if (st.attrList("preset_modes").isNotEmpty()) return true
            return modes.isNotEmpty() && modes.all { it == "heat" || it == "off" }
        }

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

            val byId = states.associateBy { it.entityId }
            val climateStates = byDomain["climate"].orEmpty()
            // 在线优先，其次按名称；离线设备仍占槽位可被用户手动换掉
            val acOrder = compareBy<HassState>({ it.state == "unavailable" }, { it.friendlyName })
            val acs = climateStates.filter { !isBlanket(it) }.sortedWith(acOrder)
            val blankets = climateStates.filter { isBlanket(it) }.sortedWith(acOrder)

            var next = current

            // 1.3.1 旧单槽迁移：按实体能力放进空调或水暖毯分组
            val legacy = next.climate?.trim().orEmpty()
            if (legacy.isNotEmpty() && next.climates.all { it == null } && next.blankets.all { it == null }) {
                val st = byId[legacy]
                next = if (isBlanket(st)) {
                    next.copy(blankets = listOf(legacy, null), climate = null)
                } else {
                    next.copy(climates = listOf(legacy, null, null, null), climate = null)
                }
            }

            val lightIds = lights.map { it.entityId }
            if (next.lights.size < 4) next = next.copy(lights = next.lights + List(4 - next.lights.size) { null })
            for (i in 0 until 4) {
                if (next.lights.getOrNull(i) == null) {
                    next = next.withLight(i, lightIds.getOrNull(i))
                }
            }
            if (next.scenes.size < 3) next = next.copy(scenes = next.scenes + List(3 - next.scenes.size) { null })
            for (i in 0 until 3) {
                if (next.scenes.getOrNull(i) == null) {
                    next = next.withScene(i, scenes.getOrNull(i)?.entityId)
                }
            }

            // 温控两组：跳过已出现在任意温控槽里的实体，避免重复
            val used = HashSet<String>(next.climateIds())
            if (next.climates.size < 4) next = next.copy(climates = next.climates + List(4 - next.climates.size) { null })
            for (i in 0 until 4) {
                if (next.climates.getOrNull(i) == null) {
                    val pick = acs.firstOrNull { it.entityId !in used } ?: continue
                    next = next.withClimate(i, pick.entityId)
                    used.add(pick.entityId)
                }
            }
            if (next.blankets.size < 2) next = next.copy(blankets = next.blankets + List(2 - next.blankets.size) { null })
            for (i in 0 until 2) {
                if (next.blankets.getOrNull(i) == null) {
                    val pick = blankets.firstOrNull { it.entityId !in used } ?: continue
                    next = next.withBlanket(i, pick.entityId)
                    used.add(pick.entityId)
                }
            }

            if (next.cover == null) next = next.copy(cover = byDomain["cover"].orEmpty().firstOrNull()?.entityId)
            if (next.mediaPlayer == null) next = next.copy(mediaPlayer = byDomain["media_player"].orEmpty().firstOrNull()?.entityId)

            val sensors = byDomain["sensor"].orEmpty()
            fun usableId(id: String?): Boolean {
                val s = id?.let { byId[it] } ?: return false
                return s.state != "unavailable" && s.state != "unknown"
            }
            fun sensorByClass(cls: String): String? =
                sensors.filter { it.attrString("device_class") == cls && usableId(it.entityId) }
                    .minByOrNull { it.entityId }?.entityId

            fun sensorByUnitOrId(pred: (HassState) -> Boolean): String? = sensors.firstOrNull(pred)?.entityId

            // 温湿度成对挑选：同一台传感器（id 前缀相同）的温度 + 湿度，优先「温湿度」设备且都可用
            fun sensorPrefix(id: String): String = when {
                id.contains("temperature") -> id.substringBefore("temperature")
                id.contains("relative_humidity") -> id.substringBefore("relative_humidity")
                id.contains("humidity") -> id.substringBefore("humidity")
                else -> "$id#"
            }
            val pairedSensors = sensors
                .filter { it.attrString("device_class") == "temperature" && usableId(it.entityId) }
                .mapNotNull { t ->
                    val prefix = sensorPrefix(t.entityId)
                    val h = sensors.firstOrNull {
                        it.attrString("device_class") == "humidity" && usableId(it.entityId) && sensorPrefix(it.entityId) == prefix
                    } ?: return@mapNotNull null
                    Triple(t, h, t.friendlyName.contains("温湿度"))
                }
                .sortedWith(compareByDescending<Triple<HassState, HassState, Boolean>> { it.third }.thenBy { it.first.entityId })
            val pairTemp = pairedSensors.firstOrNull()?.first?.entityId
            val pairHum = pairedSensors.firstOrNull()?.second?.entityId

            // 未绑定或绑到离线/失效的传感器时自愈到可用的一对（用户手动选的可自己再改）
            if (!usableId(next.tempSensor)) {
                next = next.copy(tempSensor = pairTemp ?: sensorByClass("temperature")
                    ?: sensorByUnitOrId { it.entityId.contains("temp") || it.attrString("unit_of_measurement") == "°C" })
            }
            if (!usableId(next.humiditySensor)) {
                next = next.copy(humiditySensor = pairHum ?: sensorByClass("humidity")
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
