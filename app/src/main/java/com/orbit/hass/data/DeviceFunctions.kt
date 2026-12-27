package com.orbit.hass.data

import com.orbit.hass.data.DeviceCatalog.Action

/** IDs are labels for local, capability-checked operations, never caller-provided service names. */
data class DialFunction(
    val key: String,
    val label: String,
    val status: String,
    val active: Boolean = false,
    @Transient val choices: List<Action> = emptyList()
) {
    val entity: String get() = key.substringBefore('#')
    val type: String get() = key.substringAfter('#')
}

object DeviceFunctions {
    fun options(s: HassState): List<DialFunction> = buildList {
        val ok = DeviceCatalog.available(s)
        val actions = DeviceCatalog.actions(s)
        val flags = s.attrLong("supported_features") ?: 0L
        fun supports(flag: Long) = flags and flag != 0L
        fun addKey(type: String, title: String, status: String = "", active: Boolean = false,
                   choices: List<Action> = emptyList()) {
            add(DialFunction(s.entityId + "#" + type, title,
                if (ok) status else DeviceCatalog.status(s), ok && active,
                if (ok) choices else emptyList()))
        }
        fun values(type: String, title: String, attr: String, service: String, field: String) {
            val values = s.attrList(attr).distinct()
            if (values.isNotEmpty()) addKey(type,title,s.attrString(field).orEmpty(),false,
                values.map { Action(it, service, mapOf(field to it)) })
        }
        fun presets() = values("preset","预设","preset_modes","set_preset_mode","preset_mode")
        val active = DeviceCatalog.active(s)
        when (s.domain) {
            "light","switch","input_boolean","fan","humidifier" -> {
                addKey("power","电源",DeviceCatalog.status(s),active,actions.filter { it.data.isEmpty() })
                if (DeviceCatalog.dimmable(s)) {
                    val pct = s.attrNumber("brightness")?.takeIf { it.isFinite() }?.let { "${Math.round(it/2.55)}%" }
                    val levels = actions.filter { "brightness_pct" in it.data }
                    addKey("brightness","亮度",if (active) pct ?: "调节" else "已关",active,levels)
                    for (level in listOf(25,50,75,100)) addKey("level$level","$level%","亮度",active && pct == "$level%",
                        levels.filter { it.data["brightness_pct"] == level })
                }
                if (s.domain == "fan") {
                    if (supports(1)) addKey("speed","风速",s.attrNumber("percentage")?.let { "${it.toInt()}%" } ?: "调节",
                        false,listOf(25,50,75,100).map { Action("$it%", "set_percentage",mapOf("percentage" to it)) })
                    if (supports(2)) {
                        val on = s.attrBool("oscillating") == true
                        addKey("oscillate","摇头",if (on) "已开" else "已关",on,
                            listOf(Action("摇头","oscillate",mapOf("oscillating" to !on))))
                    }
                    presets()
                }
                if (s.domain == "humidifier") values("mode","模式","available_modes","set_mode","mode")
            }
            "climate" -> {
                val modes = actions.filter { it.service == "set_hvac_mode" }
                val names = s.attrList("hvac_modes")
                if ("off" in names && names.size > 1) addKey("power","电源",if (active) "已开" else "已关",active,
                    modes.filter { (it.data["hvac_mode"] == "off") == active })
                if (names.isNotEmpty()) addKey("mode","模式",modes.firstOrNull {
                    it.data["hvac_mode"] == s.state }?.label?.substringAfter("· ") ?: s.state,active,modes)
                if (supports(1) && s.attrNumber("min_temp") != null && s.attrNumber("max_temp") != null) {
                    val t = s.attrNumber("temperature")?.let { "$it°" } ?: "—"
                    addKey("temperature","温度",t,false,actions.filter { it.service == "set_temperature" })
                }
                values("fan","风速","fan_modes","set_fan_mode","fan_mode")
                values("swing","摆风","swing_modes","set_swing_mode","swing_mode")
                presets()
            }
            "media_player","cover" -> {
                for (a in actions) addKey(a.service, a.label, "", false, listOf(a))
            }
            "select","input_select" -> if (s.attrList("options").isNotEmpty()) addKey("select","选项",s.state,false,actions)
        }
        addKey("status","状态",DeviceCatalog.status(s),active)
    }

    fun all(id: String, states: Map<String,HassState>, groups: Map<String,List<String>>): List<DialFunction> {
        val own = states[id] ?: return emptyList()
        val result = options(own).toMutableList()
        for (other in groups[id].orEmpty()) {
            if (other == id) continue
            val st = states[other] ?: continue
            for (fn in options(st)) result.add(fn.copy(label = st.friendlyName + " · " + fn.label))
        }
        return result
    }
}
