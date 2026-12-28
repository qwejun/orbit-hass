package com.orbit.hass.data

import com.google.gson.JsonElement

/** Five quick panels plus an ordered, independent library of pinned HA entities. */
data class EntityBindings(
    val aliases: Map<String, String> = emptyMap(),
    val home: List<String?>? = null,
    val favorites: List<String> = emptyList(),
    val pages: List<DialPage> = DialPage.defaults(),
    val standbySeconds: Int = StandbyTimer.DEFAULT,
    // 时钟待机页：天气与室内温湿度。null 天气实体表示自动取第一个可用天气实体
    val standbyWeather: Boolean = true,
    val standbyIndoor: Boolean = true,
    val weatherEntity: String? = null,
    // 主天气不可用时切换到的备用实体；null 表示自动取其他可用天气实体（如彩云挂了用 tianqi）
    val weatherBackupEntity: String? = null,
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
    fun name(id: String, state: HassState?): String =
        aliases[id] ?: state?.friendlyName?.takeIf { it.isNotBlank() } ?: id

    // Null means follow the first four favorites. A manual blank must stay blank.
    fun homeIds(): List<String?> {
        val source = home ?: if (favorites.isNotEmpty()) favorites else
            listOf(lights.firstOrNull(), climateIds().firstOrNull(), cover, mediaPlayer)
        return List(4) { source.getOrNull(it) }
    }

    companion object {
        fun readHome(raw: JsonElement?): List<String?>? {
            if (raw == null || !raw.isJsonArray) return null
            val seen = mutableSetOf<String>()
            val array = raw.asJsonArray
            return List(4) { i ->
                if (i >= array.size()) null else array[i]
                    .takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString?.trim()?.takeIf { it.contains('.') && seen.add(it) }
            }
        }

        // One decoder for the phone configuration and the on-device preferences.
        fun readAliases(raw: JsonElement?): Map<String, String> {
            if (raw == null || !raw.isJsonObject) return emptyMap()
            return buildMap {
                for ((id, value) in raw.asJsonObject.entrySet()) {
                    if (!id.contains('.') || !value.isJsonPrimitive || !value.asJsonPrimitive.isString) continue
                    val text = value.asString.trim().filterNot { it.isISOControl() }
                    if (text.isNotEmpty() && text.length <= 24) put(id, text)
                }
            }
        }
    }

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
}
