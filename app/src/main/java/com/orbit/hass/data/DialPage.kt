package com.orbit.hass.data

import com.google.gson.JsonElement

/** Position in the list is independent of renderer type. Order maps physical positions to functions. */
data class DialPage(
    val kind: String,
    val title: String = "",
    val slots: List<String?> = List(4) { null },
    val order: List<Int> = listOf(0, 1, 2, 3),
    val entity: String = ""
) {
    val code: Int get() = kinds.indexOf(kind).coerceAtLeast(0)
    fun bindings(b: EntityBindings): EntityBindings = when (kind) {
        "home" -> if (title.isBlank()) b else b.copy(roomName = title)
        else -> b
    }

    fun withSlot(index: Int, key: String?): DialPage {
        require(kind == "device" && index in 0..3)
        val next = slots.toMutableList()
        val other = if (key == null) -1 else slots.indexOf(key)
        if (other >= 0) next[other] = slots[index]
        next[index] = key
        return copy(slots = next)
    }

    companion object {
        // printer / vacuum 排在 device 之后：既有的 page code（home=0 … clock=5、device=6）保持稳定
        val kinds = listOf("home", "lights", "climate", "media", "environment", "clock", "device", "printer", "vacuum")
        // 打印机/扫地机页不进默认表盘：连上 HA 发现对应实体后由仓库一次性补入，之后可在网页增删
        fun defaults() = kinds.filter { it != "device" && it != "printer" && it != "vacuum" }.map { DialPage(it) }
        fun read(raw: JsonElement?): List<DialPage>? {
            if (raw?.isJsonArray != true) return null
            val seen = mutableSetOf<String>()
            val result = mutableListOf<DialPage>()
            for (item in raw.asJsonArray) {
                if (!item.isJsonObject) return null
                val obj = item.asJsonObject
                fun field(k: String) = obj[k]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                val kind = field("kind") ?: return null
                if (kind !in kinds) return null
                val entity = if (kind == "device") field("entity")?.takeIf {
                    it.matches(Regex("[a-z0-9_]+[.][a-z0-9_]+"))
                } ?: return null else ""
                if (!seen.add(kind + entity)) return null
                val title = field("title").orEmpty().filterNot { it.isISOControl() }.trim().take(16)
                val order = obj["order"]?.takeIf { it.isJsonArray }?.asJsonArray?.map {
                    it.takeIf { n -> n.isJsonPrimitive }?.asString?.toIntOrNull() ?: return null
                } ?: listOf(0,1,2,3)
                if (order.sorted() != listOf(0,1,2,3)) return null
                val slots = EntityBindings.readHome(obj["slots"]) ?: List(4) { null }
                if (kind == "device" && slots.filterNotNull().any { '#' !in it }) return null
                result.add(DialPage(kind, title, slots, order, entity))
            }
            return result.takeIf { pages -> pages.any { it.kind != "clock" } }
        }
    }
}
