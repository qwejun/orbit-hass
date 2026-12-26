package com.orbit.hass.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import com.orbit.hass.web.QrCode

/** Draws a QR code for the web-config URL; white quiet zone keeps it scannable on dark panels. */
class QrCodeView(context: Context) : View(context) {
    private var modules: Array<BooleanArray>? = null
    private val darkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }
    private val bgPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    fun setContent(text: String?) {
        modules = if (text.isNullOrBlank()) null else try {
            QrCode.encode(text)
        } catch (e: Exception) {
            null
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        val m = modules ?: return
        val n = m.size
        val quiet = 2
        val cell = minOf(w, h) / (n + quiet * 2).toFloat()
        val offX = (w - cell * n) / 2f
        val offY = (h - cell * n) / 2f
        val eps = cell * 0.04f
        for (y in 0 until n) {
            for (x in 0 until n) {
                if (m[y][x]) {
                    canvas.drawRect(
                        offX + x * cell,
                        offY + y * cell,
                        offX + (x + 1) * cell + eps,
                        offY + (y + 1) * cell + eps,
                        darkPaint
                    )
                }
            }
        }
    }
}
