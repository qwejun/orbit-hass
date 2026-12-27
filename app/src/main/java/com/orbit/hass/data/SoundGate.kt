package com.orbit.hass.data

import java.util.ArrayDeque
import kotlin.math.sqrt

/**
 * Local energy gate, not a keyword recognizer. HA detects the keyword. Keep ~0.5s
 * of PCM in RAM so the first syllable is not lost while starting an Assist run.
 */
internal class SoundGate {
    private val recent = ArrayDeque<ByteArray>()
    private var size = 0
    private var noise = 65.0
    private var consecutive = 0
    private var continuous = 0
    private var blocked = false

    fun clear(waitForQuiet: Boolean = false) {
        recent.clear()
        size = 0
        consecutive = 0
        continuous = 0
        blocked = waitForQuiet
    }

    fun accept(bytes: ByteArray): Boolean {
        if (bytes.size !in 2..8192 || bytes.size % 2 != 0) return false
        var sum = 0.0
        var power = 0.0
        val samples = bytes.size / 2
        for (i in bytes.indices step 2) {
            val v = ((bytes[i].toInt() and 255) or (bytes[i+1].toInt() shl 8)).toDouble()
            power += v * v
            sum += v
        }
        val mean = sum / samples
        val rms = sqrt((power / samples - mean * mean).coerceAtLeast(0.0))
        val sound = rms >= maxOf(145.0, noise * 2.5)
        if (!sound || blocked) {
            noise += (rms - noise) * (if (blocked) 0.10 else 0.04)
            noise = noise.coerceIn(30.0, 3000.0)
        }
        if (blocked) {
            continuous = if (!sound) continuous + samples else 0
            if (continuous >= 4800) clear()
            return false
        }
        recent.addLast(bytes)
        size += bytes.size
        while (size > 16000 && recent.size > 1) size -= recent.removeFirst().size
        consecutive = if (sound) consecutive + samples else 0
        return consecutive >= 1120
    }

    fun take(): List<ByteArray> = recent.toList().also { clear() }
}
