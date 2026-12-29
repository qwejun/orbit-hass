package com.orbit.hass.data

import kotlin.math.abs
import kotlin.math.roundToInt

/** Distances in 800-pixel dial coordinates. The direction locks before any action is eligible. */
class DialDrag(
    private val start: HassState?,
    private val allowScroll: Boolean = false
) {
    enum class Mode { PRESS, PAGE, SCROLL, DIM, CANCEL }
    var mode = Mode.PRESS
        private set
    private val initial = start?.takeIf { DeviceCatalog.dimmable(it) && it.state == "on" }
        ?.attrNumber("brightness")?.takeIf { it.isFinite() && it in 0.0..255.0 }
        ?.let { (it / 2.55).roundToInt().coerceIn(1, 100) }
    var percent = initial ?: 0
        private set
    var travel = 0f
        private set
    /** 纵向拖动位移（供首页列表滚动），向下为正。 */
    var scrollDy = 0f
        private set

    fun move(dx: Float, dy: Float) {
        if (mode == Mode.PRESS) {
            if (dx * dx + dy * dy <= 16f * 16f) return
            mode = when {
                abs(dx) > abs(dy) -> Mode.PAGE
                allowScroll -> Mode.SCROLL
                initial != null && abs(dy) > abs(dx) * 1.3f -> Mode.DIM
                else -> Mode.CANCEL
            }
        }
        when (mode) {
            Mode.DIM -> {
                if (abs(dx) > 96f) mode = Mode.CANCEL
                else percent = (initial!! - (dy / 2f).roundToInt()).coerceIn(1, 100)
            }
            Mode.PAGE -> travel = (-dx / 800f).coerceIn(-0.8f, 0.8f)
            Mode.SCROLL -> scrollDy = dy
            else -> Unit
        }
    }

    fun brightness(live: HassState?, online: Boolean): Int? {
        if (!online || mode != Mode.DIM || percent == initial || live == null || start == null) return null
        if (live.entityId != start.entityId || live.state != "on" || !DeviceCatalog.dimmable(live)) return null
        return percent.takeIf { live.attrNumber("brightness") == start.attrNumber("brightness") }
    }
}
