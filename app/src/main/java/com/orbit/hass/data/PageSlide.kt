package com.orbit.hass.data

import kotlin.math.floor
import kotlin.math.roundToInt

/** Both pages share exactly one integer seam, including wraparound and reverse drags. */
object PageSlide {
    fun first(offset: Float): Int = floor(offset).toInt()

    fun seam(offset: Float, width: Int): Int =
        ((1f - (offset - first(offset))) * width).roundToInt().coerceIn(0, width)
}
