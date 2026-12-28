package com.orbit.hass.data

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Read-only data for the standby clock: current weather (from a HA weather entity) and
 * indoor temperature/humidity (from sensor entities). Pure functions so JVM checks can cover them.
 */
object StandbyInfo {
    data class Weather(
        val code: String,
        val text: String,
        // 今日高低温，如「↑7° ↓-2°」；天气实体不带高低温属性时为 null
        val highLow: String? = null,
        // 轮换副信息：分钟级降水、空气质量、室外湿度、风；实体内没有对应属性时为空
        val details: List<String> = emptyList()
    )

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
        return Weather(
            code = code,
            text = listOfNotNull(temp, label(code)).joinToString(" "),
            highLow = highLow(s),
            details = details(s)
        )
    }

    /** Returns e.g. "室内 21° · 46%" or null when disabled or no sensor value is available. */
    fun indoor(states: Map<String, HassState>, b: EntityBindings): String? {
        if (!b.standbyIndoor) return null
        val temp = pick(states, b.tempSensor, "temperature", TEMP_SKIP)?.let { tempText(it) }
        val hum = pick(states, b.humiditySensor, "humidity", HUM_SKIP)?.let { humidityText(it) }
        if (temp == null && hum == null) return null
        return "室内 " + listOfNotNull(temp, hum).joinToString(" · ")
    }

    // 空气质量等级（中国 HJ 633 标准）
    fun aqiLevel(aqi: Int): String = when {
        aqi <= 50 -> "优"
        aqi <= 100 -> "良"
        aqi <= 150 -> "轻度"
        aqi <= 200 -> "中度"
        aqi <= 300 -> "重度"
        else -> "严重"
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

    // 温度统一取整（室外与室内），与网页预览一致。
    private fun formatTemp(v: Double): String = "${v.roundToInt()}°"

    private fun num(v: Double): String =
        if (abs(v - v.roundToInt()) < 0.05) v.roundToInt().toString() else String.format(Locale.US, "%.1f", v)

    // 今日高低温：tianqi 提供 temphigh/templow；缺任一项则不显示，避免误导。
    private fun highLow(s: HassState): String? {
        val hi = s.attrNumber("temphigh") ?: return null
        val lo = s.attrNumber("templow") ?: return null
        return "↑${formatTemp(hi)} ↓${formatTemp(lo)}"
    }

    // 天气副信息：只读取实体属性，不发额外请求；缺哪个就跳过哪个。
    private fun details(s: HassState): List<String> {
        val out = ArrayList<String>()
        s.attrString("forecast_minutely")?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        s.attrNumber("aqi")?.let {
            val aqi = it.roundToInt()
            out.add("空气 ${aqiLevel(aqi)} $aqi")
        }
        s.attrNumber("humidity")?.let { out.add("室外湿度 ${it.roundToInt()}%") }
        wind(s)?.let { out.add(it) }
        return out
    }

    private fun wind(s: HassState): String? {
        val bearing = s.attrString("wind_bearing")?.trim().orEmpty()
        val speed = s.attrNumber("wind_speed")
        if (bearing.isEmpty() && speed == null) return null
        val dir = when {
            bearing.isEmpty() -> ""
            // 数值为角度（0=北，顺时针）；tianqi 直接给「西北风」这类文字
            bearing.toDoubleOrNull() != null -> compass(bearing.toDouble())
            else -> bearing
        }
        val sp = speed?.let {
            val unit = s.attrString("wind_speed_unit")?.trim().orEmpty()
            num(it) + unit
        }.orEmpty()
        return listOf(dir, sp).filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun compass(deg: Double): String {
        val dirs = arrayOf("北风", "东北风", "东风", "东南风", "南风", "西南风", "西风", "西北风")
        val idx = (((deg % 360 + 360) % 360 + 22.5) / 45.0).toInt() % 8
        return dirs[idx]
    }

    private fun tempText(s: HassState): String? {
        val v = s.state.toDoubleOrNull() ?: return null
        val unit = s.attrString("unit_of_measurement") ?: ""
        val n = v.roundToInt()
        return when {
            unit.startsWith("°F") -> "${n}°F"
            unit.startsWith("°") || unit.isBlank() -> "${n}°"
            else -> "$n $unit"
        }
    }

    private fun humidityText(s: HassState): String? {
        val v = s.state.toDoubleOrNull() ?: return null
        val unit = s.attrString("unit_of_measurement") ?: "%"
        val n = v.roundToInt()
        return if (unit.isBlank() || unit == "%") "${n}%" else "$n $unit"
    }
}
