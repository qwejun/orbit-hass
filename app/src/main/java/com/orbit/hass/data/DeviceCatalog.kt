package com.orbit.hass.data

/** Stateless mapping. An unknown domain is visible but has no control actions. */
object DeviceCatalog {
    val names = mapOf(
        "light" to "灯光", "switch" to "开关", "fan" to "风扇", "cover" to "窗帘",
        "climate" to "温控", "media_player" to "媒体", "sensor" to "传感器",
        "binary_sensor" to "二元传感器", "input_boolean" to "辅助开关",
        "humidifier" to "湿度控制", "scene" to "场景", "vacuum" to "扫地机",
        "select" to "选项", "input_select" to "辅助选项"
    )
    data class Action(val label: String, val service: String, val data: Map<String, Any> = emptyMap())

    fun available(s: HassState?) = s != null && s.state !in setOf("unavailable", "unknown", "")
    fun active(s: HassState?): Boolean {
        if (s == null || !available(s)) return false
        return when (s.domain) {
            "climate" -> s.state != "off"
            "media_player" -> s.state == "playing"
            "cover" -> s.state == "open" || s.state == "opening"
            "vacuum" -> s.state == "cleaning"
            "light", "switch", "input_boolean", "fan", "humidifier" -> s.state == "on"
            else -> false
        }
    }

    fun quickService(s: HassState?): String? {
        if (s == null || s.domain !in setOf("light", "switch", "input_boolean", "fan", "humidifier")) return null
        return when (s.state) {
            "on" -> "turn_off"
            "off" -> "turn_on"
            else -> null
        }
    }

    fun status(s: HassState?): String = when (s?.state) {
        null -> "未找到"
        "unavailable" -> "离线"
        "unknown" -> "未知"
        "on" -> "已开"
        "off" -> "已关"
        "playing" -> "播放中"
        "paused" -> if (s.domain == "vacuum") "已暂停" else "暂停"
        "idle" -> "空闲"
        "cleaning" -> "清扫中"
        "returning" -> "回充中"
        "docked" -> "已回坞"
        "error" -> "故障"
        "open" -> "已打开"
        "closed" -> "已关闭"
        else -> s.state + s.attrString("unit_of_measurement").orEmpty()
    }

    fun type(id: String): String = id.substringBefore('.').let { names[it] ?: it }

    fun filter(
        ids: List<String>, states: Map<String, HassState>, aliases: Map<String, String>,
        domain: String?, query: String, rooms: Rooms = emptyMap(), roomId: String? = null
    ): List<String> {
        val key = query.trim()
        if (key.isEmpty() && domain == null && roomId == null) return ids
        return ids.filter { id ->
            (roomId == null || rooms[id]?.id.orEmpty() == roomId) &&
                (domain == null || id.substringBefore('.') == domain) &&
                (key.isEmpty() || id.contains(key, true) || type(id).contains(key, true) ||
                    rooms[id]?.name?.contains(key, true) == true || aliases[id]?.contains(key, true) == true || states[id]?.friendlyName?.contains(key, true) == true)
        }
    }

    private val dimModes = setOf("brightness", "color_temp", "hs", "rgb", "rgbw", "rgbww", "xy", "white")
    fun dimmable(s: HassState) = s.domain == "light" && s.attrList("supported_color_modes").any { it in dimModes }

    fun actions(s: HassState): List<Action> = buildList {
        if (!available(s)) return@buildList
        val flags = s.attrLong("supported_features") ?: 0L
        fun feature(bit: Long, label: String, service: String) {
            if (flags and bit != 0L) add(Action(label, service))
        }
        when (s.domain) {
            "light", "switch", "input_boolean", "fan", "humidifier" -> {
                if (s.state == "off") add(Action("打开", "turn_on"))
                if (s.state == "on") add(Action("关闭", "turn_off"))
                if (dimmable(s)) {
                    for (pct in listOf(25, 50, 75, 100))
                        add(Action("亮度 $pct%", "turn_on", mapOf("brightness_pct" to pct)))
                }
            }
            "cover" -> if (s.attrString("device_class") in setOf("curtain", "blind", "shade", "shutter", "awning")) {
                feature(1, "打开", "open_cover")
                feature(8, "停止", "stop_cover")
                feature(2, "关闭", "close_cover")
            }
            "climate" -> {
                for (m in s.attrList("hvac_modes").distinct()) {
                    val label = when (m) {
                        "heat" -> "制热"; "cool" -> "制冷"; "dry" -> "除湿"; "off" -> "关闭"
                        "fan_only" -> "送风"; "auto" -> "自动"; "heat_cool" -> "冷暖"
                        else -> m
                    }
                    add(Action("模式 · $label", "set_hvac_mode", mapOf("hvac_mode" to m)))
                }
                for (p in s.attrList("preset_modes").distinct())
                    add(Action("预设 · $p", "set_preset_mode", mapOf("preset_mode" to p)))
                val value = s.attrNumber("temperature")
                val step = s.attrNumber("target_temp_step") ?: 1.0
                val lo = s.attrNumber("min_temp")
                val hi = s.attrNumber("max_temp")
                if (value != null && lo != null && hi != null && step > 0 && flags and 1L != 0L) {
                    for (dir in listOf(-1, 1)) {
                        val target = kotlin.math.round((value + step * dir) * 1000) / 1000
                        if (target in lo..hi) add(Action("设定为 $target°", "set_temperature", mapOf("temperature" to target)))
                    }
                }
            }
            "media_player" -> {
                feature(16384, "播放", "media_play")
                feature(1, "暂停", "media_pause")
                feature(16, "上一首", "media_previous_track")
                feature(32, "下一首", "media_next_track")
                feature(1024, "音量 −", "volume_down")
                feature(1024, "音量 ＋", "volume_up")
            }
            "select", "input_select" -> for (option in s.attrList("options").distinct())
                add(Action("选择 · $option", "select_option", mapOf("option" to option)))
            "vacuum" -> {
                add(Action("开始清扫", "start"))
                if (s.state == "cleaning") add(Action("暂停", "pause"))
                add(Action("回坞", "return_to_base"))
                add(Action("找机", "locate"))
                for (f in s.attrList("fan_speed_list").distinct())
                    add(Action("档位 · ${VacuumInfo.fanLabel(f) ?: f}", "set_fan_speed", mapOf("fan_speed" to f)))
            }
        }
    }
}
