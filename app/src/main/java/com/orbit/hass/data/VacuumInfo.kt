package com.orbit.hass.data

import kotlin.math.roundToInt

/** One dock tank indicator: label plus whether the sensor reports it present. */
data class VacuumTank(val label: String, val on: Boolean, val color: Int)

/** One HA `button.*` one-key routine (stateless action, e.g. 全屋清扫 / 洗拖布). */
data class VacuumProgram(val entityId: String, val name: String)

/**
 * Read-only snapshot of a robot vacuum (Roborock P10 Pro on this HA, any `vacuum.*` in general).
 * Entity prefix comes from the vacuum entity's object_id; every extra sensor/select is optional.
 */
data class VacuumInfo(
    val entityId: String,
    val prefix: String,
    val name: String,
    val state: String,
    val statusText: String,
    val offline: Boolean,
    val cleaning: Boolean,
    val paused: Boolean,
    val returning: Boolean,
    val dockBusy: Boolean,
    val charging: Boolean,
    val battery: Int?,
    val progress: Int,
    val showProgress: Boolean,
    val room: String?,
    val area: String?,
    val cleanTime: String?,
    val fanRaw: String?,
    val fan: String,
    val fanList: List<String>,
    val modeText: String?,
    val warning: String?,
    val warningCritical: Boolean,
    val tanks: List<VacuumTank>,
    val consumable: String?,
    val mapEntity: String? = null,
    val programs: List<VacuumProgram> = emptyList()
) {
    /** 环上数值：清扫/暂停/回充看清扫进度，停靠/空闲看电量。 */
    val gauge: Int get() = if (showProgress) progress else (battery ?: 0)
    val active: Boolean get() = cleaning || paused || returning
    val fanLabel: String get() = fan

    companion object {
        private const val UNKNOWN = "unknown"
        private const val UNAVAILABLE = "unavailable"
        private val OFFLINE_TOKENS = setOf("", UNKNOWN, UNAVAILABLE, "device_offline")
        private val EMPTY_TOKENS = setOf("", UNKNOWN, UNAVAILABLE, "none", "null", "empty", "device_offline")

        private val MOPPING_STATES = setOf(
            "robot_status_mopping", "clean_mop_mopping", "clean_mop_cleaning",
            "segment_mopping", "segment_clean_mop_mopping", "zoned_mopping", "zoned_clean_mop_mopping"
        )
        private val WASHING_STATES = setOf(
            "washing_the_mop", "going_to_wash_the_mop", "clean_mop_cleaning", "back_to_dock_washing_duster"
        )

        private val VACUUM_ERRORS = mapOf(
            "lidar_blocked" to "激光头被遮挡", "bumper_stuck" to "碰撞板卡住",
            "wheels_suspended" to "轮子悬空", "cliff_sensor_error" to "悬崖传感器异常",
            "main_brush_jammed" to "主刷缠绕", "side_brush_jammed" to "边刷缠绕",
            "wheels_jammed" to "轮子卡住", "robot_trapped" to "机器被困",
            "no_dustbin" to "尘盒未装", "strainer_error" to "滤网异常",
            "low_battery" to "电量过低", "charging_error" to "充电异常",
            "battery_error" to "电池异常", "wall_sensor_dirty" to "沿墙传感器脏",
            "robot_tilted" to "机器倾斜", "side_brush_error" to "边刷异常",
            "fan_error" to "风机异常", "return_to_dock_fail" to "回充失败",
            "filter_blocked" to "滤网堵塞", "robot_on_carpet" to "机器在毯上",
            "invisible_wall_detected" to "检测到虚拟墙", "dock" to "基座异常",
            "dock_locator_error" to "基座定位异常", "internal_error" to "内部错误",
            "clear_water_box_exception" to "清水箱异常", "dirty_water_box_hoare" to "污水箱异常",
            "optical_flow_sensor_dirt" to "下视传感器脏", "vibrarise_jammed" to "拖布支架卡住"
        )

        private val DOCK_ERRORS = mapOf(
            "water_empty" to "清水箱缺水，请加水", "waste_water_tank_full" to "污水箱已满，请倒水",
            "no_dustbin_or_filter" to "尘盒滤网缺失", "duct_blockage" to "风道堵塞",
            "auto_empty_dock_fan_error" to "集尘风机异常",
            "auto_empty_dock_voltage_error" to "基座电压异常",
            "maintenance_brush_jammed" to "维护刷卡住", "dirty_tank_latch_open" to "污水箱未扣紧",
            "no_dustbin" to "尘盒未装", "cleaning_tank_full_or_blocked" to "清水箱满或堵塞",
            "check_clean_carouse" to "检查清洁槽", "clean_carousel_exception" to "清洁槽异常"
        )

        fun find(states: Map<String, HassState>): VacuumInfo? {
            val vac = states.values
                .filter { it.domain == "vacuum" }
                .sortedWith(compareBy({ it.state in OFFLINE_TOKENS }, { it.entityId }))
                .firstOrNull() ?: return null
            val prefix = vac.objectId
            val raw = vac.state.trim().lowercase()

            fun findState(domain: String, suffix: String): HassState? = states["$domain.${prefix}_$suffix"]
            fun num(suffix: String): Double? = findState("sensor", suffix)?.state?.trim()?.toDoubleOrNull()
            fun clean(v: String?): String? = v?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() !in EMPTY_TOKENS }

            val sensorStatus = clean(findState("sensor", "status")?.state)?.lowercase()
            val offline = raw in OFFLINE_TOKENS || sensorStatus == "device_offline"
            val cleaning = !offline && raw == "cleaning"
            val paused = !offline && raw == "paused"
            val returning = !offline && raw == "returning"
            val docked = !offline && raw == "docked"
            val mopping = cleaning && sensorStatus in MOPPING_STATES
            val dockBusy = docked && (sensorStatus in WASHING_STATES || sensorStatus == "emptying_the_bin")
            val charging = docked && !dockBusy &&
                (sensorStatus in setOf("charging", "charging_complete") ||
                    findState("binary_sensor", "charging")?.state == "on")

            val statusText = when {
                offline -> "离线"
                raw == "error" || sensorStatus == "error" -> "故障"
                cleaning -> if (mopping) "拖地中" else "清扫中"
                paused -> "已暂停"
                returning -> "回充中"
                docked -> when {
                    sensorStatus in WASHING_STATES -> "洗拖布中"
                    sensorStatus == "emptying_the_bin" -> "集尘中"
                    sensorStatus == "charging_problem" -> "充电异常"
                    sensorStatus == "charging_complete" -> "已充满"
                    charging -> "充电中"
                    else -> "已回坞"
                }
                raw == "idle" -> "空闲"
                else -> clean(vac.state) ?: "空闲"
            }

            val battery = num("battery")?.roundToInt()?.coerceIn(0, 100)
            val progress = num("cleaning_progress")?.roundToInt()?.coerceIn(0, 100) ?: 0
            val showProgress = cleaning || paused || returning
            val room = clean(findState("sensor", "current_room")?.state)
            val area = num("cleaning_area")?.takeIf { it >= 0 }?.let { sqm(it) }
            val cleanTime = num("cleaning_time")?.takeIf { it > 0 }?.let { minutes(it) }

            val fanRaw = clean(vac.attrString("fan_speed"))?.lowercase()
            val fanList = vac.attrList("fan_speed_list").map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }.distinct().ifEmpty { listOfNotNull(fanRaw) }
            val fan = fanLabel(fanRaw) ?: "—"

            val modeText = listOfNotNull(
                clean(states["select.${prefix}_cleaning_mode"]?.state)?.let { "清扫 " + cleaningModeLabel(it) },
                clean(states["select.${prefix}_mop_intensity"]?.state)?.let { "拖地 " + mopIntensityLabel(it) }
            ).joinToString(" · ").takeIf { it.isNotEmpty() }

            // 基座实体前缀与扫地机前缀不同（如 ke_ting_p10_pro → p10_pro_dock），按 *_dock_error 反查
            val dockPrefix = dockPrefix(states, prefix)
            val dockErrorState = dockPrefix?.let { clean(states["sensor.${it}_dock_error"]?.state)?.lowercase() }
                ?.takeIf { it !in setOf("ok", "none") }

            var critical = false
            var warning: String? = null
            if (!offline) {
                val vacErr = clean(findState("sensor", "vacuum_error")?.state)?.lowercase()
                    ?.takeIf { it !in setOf("none", "ok") }
                if (raw == "error" || vacErr != null) {
                    critical = true
                    warning = vacErr?.let { VACUUM_ERRORS[it] ?: it.replace('_', ' ') } ?: "吸尘出错"
                } else if (dockErrorState != null) {
                    warning = DOCK_ERRORS[dockErrorState] ?: dockErrorState.replace('_', ' ')
                } else if (findState("binary_sensor", "water_shortage")?.state == "on") {
                    warning = "清水箱缺水，请加水"
                }
            }

            val tanks = buildList {
                if (dockPrefix != null) {
                    states["binary_sensor.${dockPrefix}_clean_water_box"]?.let {
                        add(VacuumTank("清水", it.state == "on", 0xFF6CC0FF.toInt()))
                    }
                    states["binary_sensor.${dockPrefix}_dirty_water_box"]?.let {
                        add(VacuumTank("脏水", it.state == "on", 0xFFFFC76A.toInt()))
                    }
                    states["binary_sensor.${dockPrefix}_cleaning_fluid"]?.let {
                        add(VacuumTank("清洁液", it.state == "on", 0xFF7FE3C4.toInt()))
                    }
                }
            }

            // 耗材：任一项剩余小时数为负视为超期，取最严重（最小）的一项提示
            val consumables = listOf(
                "主刷" to num("main_brush_time_left"),
                "边刷" to num("side_brush_time_left"),
                "滤网" to num("filter_time_left"),
                "传感器" to num("sensor_time_left"),
                "基座滤网" to dockPrefix?.let { states["sensor.${it}_strainer_time_left"]?.state?.trim()?.toDoubleOrNull() }
            )
            val consumable = consumables
                .filter { it.second != null && it.second!! < 0.0 }
                .minByOrNull { it.second!! }
                ?.let { "${it.first}需更换" }

            val name = vac.friendlyName.trim().ifEmpty { prefix }

            // 地图：HA image 实体（石头集成一般为 image.<prefix>_map_0）
            val mapEntity = states.keys
                .filter { it.startsWith("image.${prefix}_map") }
                .sortedWith(compareBy({ it != "image.${prefix}_map_0" }, { it }))
                .firstOrNull()

            // 一键程序：同前缀的 button.*，显示名取 friendly_name
            val programs = states.values
                .filter { it.domain == "button" && it.objectId.startsWith("${prefix}_") }
                .sortedBy { it.entityId }
                .map { b ->
                    val fallback = b.objectId.removePrefix("${prefix}_").replace('_', ' ')
                    val shown = b.friendlyName.trim()
                    // 石头等集成会给一键程序加机型前缀（如 "P10 Pro 强力清扫"），面板上只留程序名
                    val short = shown.removePrefix("$name ").removePrefix("$name·").trim()
                    VacuumProgram(b.entityId, short.ifEmpty { shown.ifEmpty { fallback } })
                }

            return VacuumInfo(
                entityId = vac.entityId, prefix = prefix, name = name,
                state = raw, statusText = statusText, offline = offline,
                cleaning = cleaning, paused = paused, returning = returning,
                dockBusy = dockBusy, charging = charging,
                battery = battery, progress = progress, showProgress = showProgress,
                room = room, area = area, cleanTime = cleanTime,
                fanRaw = fanRaw, fan = fan, fanList = fanList, modeText = modeText,
                warning = warning, warningCritical = critical,
                tanks = tanks, consumable = consumable,
                mapEntity = mapEntity, programs = programs
            )
        }

        fun fanLabel(raw: String?): String? {
            val key = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            return when (key) {
                "quiet" -> "安静"; "balanced" -> "标准"; "turbo" -> "强力"; "max" -> "最大"
                "max_plus" -> "超强"; "off" -> "关闭"; "smart_mode" -> "智能"; "custom" -> "自定义"
                else -> key
            }
        }

        private fun cleaningModeLabel(raw: String): String = when (raw.trim().lowercase()) {
            "smart_mode" -> "智能"; "vac_and_mop" -> "扫拖"; "vacuum" -> "仅扫"
            "mop" -> "仅拖"; "custom" -> "自定义"; else -> raw.trim()
        }

        private fun mopIntensityLabel(raw: String): String = when (raw.trim().lowercase()) {
            "smart_mode" -> "智能"; "off" -> "关"; "low" -> "低"; "medium" -> "中"; "high" -> "高"
            "custom_water_flow", "custom" -> "自定义"; else -> raw.trim()
        }

        private fun dockPrefix(states: Map<String, HassState>, prefix: String): String? {
            val candidates = states.keys
                .filter { it.startsWith("sensor.") && it.endsWith("_dock_error") }
                .map { it.removePrefix("sensor.").removeSuffix("_dock_error") }
            if (candidates.isEmpty()) return null
            val exact = "${prefix}_dock"
            if (exact in candidates) return exact
            // ke_ting_p10_pro → p10_pro_dock：型号尾段相同即视为同一台机器的基座
            return candidates.firstOrNull { c ->
                val model = c.removeSuffix("_dock")
                c.endsWith("_dock") && model.isNotEmpty() && prefix.endsWith(model)
            } ?: candidates.first()
        }

        private fun sqm(v: Double): String {
            val r = (v * 10.0).roundToInt() / 10.0
            return if (r == r.toLong().toDouble()) "${r.toLong()} m²" else "$r m²"
        }

        private fun minutes(v: Double): String {
            val m = v.roundToInt().coerceAtLeast(1)
            val h = m / 60
            val rem = m % 60
            return when {
                h <= 0 -> "$m 分"
                rem == 0 -> "$h 时"
                else -> "$h 时 $rem 分"
            }
        }
    }
}
