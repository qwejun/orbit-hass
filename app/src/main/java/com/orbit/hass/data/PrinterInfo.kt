package com.orbit.hass.data

import com.google.gson.JsonArray
import kotlin.math.roundToInt

/** A heater reading: current temperature plus target (target < 10 means off / no target). */
data class PrinterTemp(val current: Double? = null, val target: Double? = null) {
    val heating: Boolean get() = (target ?: 0.0) >= 10.0
    fun text(): String {
        val c = current?.let { it.roundToInt().toString() } ?: "—"
        val t = target?.takeIf { it >= 10.0 }?.roundToInt()
        return if (t != null) "$c/$t°" else "$c°"
    }
}

/** One AMS tray: real filament colour when present, hollow when empty, ring when active. */
data class PrinterTray(val slot: Int, val color: Int, val empty: Boolean, val active: Boolean)

/**
 * Read-only snapshot of a Bambu Lab printer exposed by the greghesp/ha-bambulab integration.
 * Entity prefix is derived from `sensor.<prefix>_print_status`; every other entity is optional,
 * so a partial or offline printer still renders whatever readings exist.
 */
data class PrinterInfo(
    val prefix: String,
    val model: String,
    val name: String,
    val status: String,
    val statusText: String,
    val progress: Int,
    val task: String?,
    val layer: String?,
    val remaining: String?,
    val elapsed: String?,
    val weight: String?,
    val speed: String?,
    val nozzle: PrinterTemp,
    val bed: PrinterTemp,
    val chamber: PrinterTemp,
    val trays: List<PrinterTray>,
    val amsHumidity: Int?,
    val lightEntity: String?,
    val lightOn: Boolean,
    val errorCount: Int
) {
    val running: Boolean get() = status == "running" || status == "prepare" || status == "slicing"
    val paused: Boolean get() = status == "pause"
    val finished: Boolean get() = status == "finish"
    val failed: Boolean get() = status == "failed"
    val idle: Boolean get() = status == "idle" || status == "init" || status == ""
    val offline: Boolean get() = status == "offline" || status == "unavailable" || status == "unknown"
    val activeTray: PrinterTray? get() = trays.firstOrNull { it.active }

    companion object {
        private const val UNKNOWN = "unknown"
        private const val UNAVAILABLE = "unavailable"
        private val EMPTY_TOKENS = setOf("", UNKNOWN, UNAVAILABLE, "none", "null", "empty")

        fun find(states: Map<String, HassState>): PrinterInfo? {
            val statusId = states.keys
                .filter { it.startsWith("sensor.") && it.endsWith("_print_status") }
                .minOrNull() ?: return null
            val prefix = statusId.removePrefix("sensor.").removeSuffix("_print_status")
            if (prefix.isEmpty()) return null
            fun s(domain: String, suffix: String): HassState? = states["$domain.${prefix}_$suffix"]
            fun num(suffix: String): Double? = s("sensor", suffix)?.state?.toDoubleOrNull()
            fun text(suffix: String): String? = s("sensor", suffix)?.state?.trim()
                ?.takeIf { it.isNotEmpty() && it.lowercase() !in EMPTY_TOKENS }

            val rawStatus = text("print_status")?.lowercase() ?: UNAVAILABLE
            val status = if (rawStatus in EMPTY_TOKENS) UNAVAILABLE else rawStatus
            val statusText = when (status) {
                "running" -> "打印中"
                "prepare" -> "准备中"
                "slicing" -> "切片中"
                "pause" -> "已暂停"
                "finish" -> "已完成"
                "failed" -> "打印失败"
                "idle" -> "空闲"
                "init" -> "初始化"
                "offline" -> "离线"
                UNKNOWN -> "未知"
                UNAVAILABLE -> "离线"
                else -> status
            }
            val offline = status == "offline" || status == UNKNOWN || status == UNAVAILABLE
            val finished = status == "finish"

            // 进度：空闲/离线时不沿用上一次的 100%，避免看着像还在任务里
            val rawProgress = num("print_progress")?.coerceIn(0.0, 100.0) ?: 0.0
            val progress = when {
                offline || status == "idle" || status == "init" -> 0
                finished -> 100
                else -> rawProgress.roundToInt().coerceIn(0, 100)
            }

            val task = if (offline || status == "idle" || status == "init") null else text("task_name")?.takeIf {
                it.lowercase() !in EMPTY_TOKENS
            }

            val curLayer = num("current_layer")?.roundToInt()
            val totalLayer = num("total_layer_count")?.roundToInt()
            val layer = if (!offline && totalLayer != null && totalLayer > 0 && curLayer != null && curLayer >= 0)
                "${curLayer.coerceAtMost(totalLayer)} / $totalLayer 层" else null

            val remainH = num("remaining_time")
            val remaining = if (!offline && remainH != null && remainH > 0) "剩余 " + duration(remainH) else null
            val elapsedH = num("print_elapsed_time")
            val elapsed = if (!offline && elapsedH != null && elapsedH > 0) duration(elapsedH) else null

            val weight = num("print_weight")?.takeIf { it > 0 }?.let { grams(it) }

            val speed = when (val sp = text("speed_profile")?.lowercase()) {
                null -> null
                "silent" -> "静音"
                "standard" -> "标准"
                "sport" -> "运动"
                "ludicrous" -> "狂暴"
                else -> sp
            }.takeIf { !offline }

            val nozzle = PrinterTemp(
                num("nozzle_temperature") ?: num("left_nozzle_temperature"),
                num("nozzle_target_temperature") ?: num("left_nozzle_target_temperature")
            )
            val bed = PrinterTemp(num("bed_temperature"), num("bed_target_temperature"))
            val chamber = PrinterTemp(num("chamber_temperature"), num("chamber_target_temperature"))

            // AMS 料盘：颜色取属性 color（#RRGGBBAA），透明度为 00 或状态为 Empty 视为空盘
            val taskState = s("sensor", "task_name")
            val activeFromSensor = activeSlot(text("active_tray"))
            val activeFromTask = mappingSlot(taskState)
            val activeSlot = activeFromSensor ?: activeFromTask
            val trays = (1..4).mapNotNull { slot ->
                val st = s("sensor", "ams_1_tray_$slot") ?: return@mapNotNull null
                val raw = st.state.trim()
                val color = parseFilamentColor(st.attrString("color"))
                val empty = raw.lowercase() in EMPTY_TOKENS || (raw.equals("Empty", true)) || color == null
                PrinterTray(slot, color ?: 0xFF9FB0C2.toInt(), empty, slot == activeSlot && !empty)
            }

            val humidity = num("ams_1_humidity")?.roundToInt()

            val light = s("light", "chamber_light")
            val lightEntity = light?.entityId
            val lightOn = light?.state == "on"

            var errors = 0
            s("binary_sensor", "hms_errors")?.takeIf { it.state == "on" }?.let {
                errors += (it.attrLong("Count") ?: 1L).toInt().coerceAtLeast(1)
            }
            s("binary_sensor", "print_error")?.takeIf { it.state == "on" }?.let { errors += 1 }

            val model = prefix.substringBefore('_').uppercase().ifEmpty { "拓竹" }
            val name = text("printer_name")?.takeIf { it.lowercase() !in EMPTY_TOKENS } ?: model

            return PrinterInfo(
                prefix = prefix, model = model, name = name,
                status = status, statusText = statusText, progress = progress,
                task = task, layer = layer, remaining = remaining, elapsed = elapsed,
                weight = weight, speed = speed,
                nozzle = nozzle, bed = bed, chamber = chamber,
                trays = trays, amsHumidity = humidity,
                lightEntity = lightEntity, lightOn = lightOn, errorCount = errors
            )
        }

        fun duration(hours: Double): String {
            val minutes = (hours * 60.0).roundToInt().coerceAtLeast(1)
            val h = minutes / 60
            val m = minutes % 60
            return when {
                h <= 0 -> "$m 分钟"
                m == 0 -> "$h 小时"
                else -> "$h 小时 $m 分"
            }
        }

        fun grams(v: Double): String {
            val rounded = (v * 10.0).roundToInt() / 10.0
            return if (rounded == rounded.toLong().toDouble()) "${rounded.toLong()} g" else "$rounded g"
        }

        /** "#RRGGBB" / "#RRGGBBAA"; fully transparent or malformed colours mean no filament. */
        fun parseFilamentColor(raw: String?): Int? {
            val hex = raw?.trim()?.removePrefix("#") ?: return null
            if (hex.length != 6 && hex.length != 8) return null
            val rgb = hex.substring(0, 6).toLongOrNull(16) ?: return null
            val alpha = if (hex.length == 8) hex.substring(6, 8).toLongOrNull(16) ?: 255L else 255L
            if (alpha == 0L) return null
            return (0xFF000000L or rgb).toInt()
        }

        private fun activeSlot(raw: String?): Int? {
            val t = raw?.trim()?.lowercase() ?: return null
            if (t in EMPTY_TOKENS || t == "external") return null
            Regex("tray\\s*(\\d)").find(t)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
            return t.toIntOrNull()?.takeIf { it in 1..4 }
        }

        // task_name 的 ams_mapping: [{"ams":0,"tray":3}]，tray 为 0 基，对应料盘 4
        private fun mappingSlot(task: HassState?): Int? {
            val arr = task?.attributes?.get("ams_mapping") as? JsonArray ?: return null
            val first = arr.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val tray = first.get("tray")?.takeIf { it.isJsonPrimitive }?.asInt ?: return null
            return (tray + 1).takeIf { it in 1..4 }
        }
    }
}
