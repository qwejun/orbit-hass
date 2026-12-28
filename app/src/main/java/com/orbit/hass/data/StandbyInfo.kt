package com.orbit.hass.data

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Read-only data for the standby clock: current weather (from a HA weather entity) and
 * indoor temperature/humidity (from sensor entities). Pure functions so JVM checks can cover them.
 */
object StandbyInfo {
    data class Weather(val code: String, val text: String)

    // 空调外机/打印机/浴霸等设备的温度读数不是室内环境温度，自动匹配时跳过。
    private val TEMP_SKIP = listOf(
        "室外", "outdoor", "排气", "排风", "管温", "pipe", "热床", "喷嘴", "喷头", "nozzle",
        "bed", "仓", "chamber", "模块", "module", "打印机", "露点", "dew", "空调"
    )
    private val HUM_SKIP = listOf("室外", "outdoor", "排气", "管", "pipe", "仓", "chamber", "打印机", "ams")

    fun label(code: String): String = when (code.lowercase(Locale.US)) {
        "sunny", "clear-night" -> "晴"
        "partlycloudy" -> "多云"
        "cloudy" -> "阴"
        "rainy", "pouring" -> "雨"
        "snowy", "snowy-rainy" -> "雪"
        "fog" -> "雾"
        "hail" -> "冰雹"
        "lightning", "lightning-rainy" -> "雷雨"
        "windy", "windy-variant" -> "风"
        "exceptional" -> "异常"
        else -> code
    }

    fun weather(states: Map<String, HassState>, b: EntityBindings): Weather? {
        if (!b.standbyWeather) return null
        val usable = states.values
            .filter { it.domain == "weather" && usable(it.state) }
            .sortedBy { it.entityId }
        val primaryId = b.weatherEntity?.takeIf { it.startsWith("weather.") }
        // 主实体：显式指定时只认它；留空时取第一个可用天气实体
        var s = when {
            primaryId != null -> usable.firstOrNull { it.entityId == primaryId }
            b.weatherEntity == null -> usable.firstOrNull()
            else -> null
        }
        if (s == null) {
            // 主实体缺失或不可用（如彩云 API 失效）：显式备用优先，未指定则自动换其他可用天气实体
            val backupId = b.weatherBackupEntity?.takeIf { it.startsWith("weather.") && it != primaryId }
            s = if (backupId != null) usable.firstOrNull { it.entityId == backupId }
            else usable.firstOrNull { it.entityId != primaryId }
        }
        s ?: return null
        val code = s.state.lowercase(Locale.US)
        val temp = s.attrNumber("temperature")?.let { formatTemp(it) }
        return Weather(code, listOfNotNull(temp, label(code)).joinToString(" "))
    }

    /** Returns e.g. "室内 21° · 46%" or null when disabled or no sensor value is available. */
    fun indoor(states: Map<String, HassState>, b: EntityBindings): String? {
        if (!b.standbyIndoor) return null
        val temp = pick(states, b.tempSensor, "temperature", TEMP_SKIP)?.let { tempText(it) }
        val hum = pick(states, b.humiditySensor, "humidity", HUM_SKIP)?.let { humidityText(it) }
        if (temp == null && hum == null) return null
        return "室内 " + listOfNotNull(temp, hum).joinToString(" · ")
    }

    private fun usable(state: String): Boolean =
        state.isNotBlank() && state != "unknown" && state != "unavailable"

    private fun pick(states: Map<String, HassState>, selected: String?, dc: String, skip: List<String>): HassState? {
        if (selected != null) {
            return states[selected]?.takeIf { it.domain == "sensor" && it.state.toDoubleOrNull() != null }
        }
        return states.values
            .filter {
                it.domain == "sensor" && it.attrString("device_class") == dc && it.state.toDoubleOrNull() != null
            }
            .sortedBy { it.entityId }
            .firstOrNull { s ->
                val name = s.friendlyName.lowercase(Locale.US)
                skip.none { name.contains(it) }
            }
    }

    // 户外天气温度取整，与网页预览一致；室内传感器保留原始精度。
    private fun formatTemp(v: Double): String = "${v.roundToInt()}°"

    private fun num(v: Double): String =
        if (abs(v - v.roundToInt()) < 0.05) v.roundToInt().toString() else String.format(Locale.US, "%.1f", v)

    private fun tempText(s: HassState): String? {
        val v = s.state.toDoubleOrNull() ?: return null
        val unit = s.attrString("unit_of_measurement") ?: ""
        return when {
            unit.startsWith("°F") -> num(v) + "°F"
            unit.startsWith("°") || unit.isBlank() -> num(v) + "°"
            else -> "${num(v)} $unit"
        }
    }

    private fun humidityText(s: HassState): String? {
        val v = s.state.toDoubleOrNull() ?: return null
        val unit = s.attrString("unit_of_measurement") ?: "%"
        return if (unit.isBlank() || unit == "%") "${num(v)}%" else "${num(v)} $unit"
    }
}
