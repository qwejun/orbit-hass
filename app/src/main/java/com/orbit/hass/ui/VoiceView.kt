package com.orbit.hass.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Bundle
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Non-modal mic button on the dial, modal speech feedback only after wake word or a tap.
 * Tap = start listening now, long press = turn the microphone off.
 */
class VoiceView(context: Context) : View(context) {
    var onListen: (() -> Unit)? = null
    var onMute: (() -> Unit)? = null
    var onDismiss: (() -> Unit)? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val type = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val captionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF1F8FF.toInt() }
    // 顶部居中、大圆里面的空白区（时钟页「晴」字上方），只画麦克风图标，不画外圈。
    // 时钟页上方没有状态胶囊，图标更靠上；其余页面避让顶部状态胶囊。
    private val mic = RectF(370f, 94f, 430f, 154f)
    private var onClock = false
    private val mute = RectF(204f, 582f, 382f, 652f)
    private val dismiss = RectF(418f, 582f, 596f, 652f)
    private val orbit = RectF(48f, 48f, 752f, 752f)
    private val blue = 0xFF70DDFF.toInt()
    private val violet = 0xFFB9AAFF.toInt()
    private val mint = 0xFF72E6C8.toInt()
    private val red = 0xFFFF938C.toInt()
    private val background = RadialGradient(400f, 290f, 430f,
        intArrayOf(0xFF172E49.toInt(), 0xFF101C2C.toInt(), 0xFF070B12.toInt()),
        null, Shader.TileMode.CLAMP)
    private var phase = "off"
    private var text = ""
    private var caption: StaticLayout? = null
    private var level = 0f
    private var smoothed = 0f
    private var target = 0
    private var longFired = false
    private val full get() = phase == "listening" || phase == "thinking" || phase == "reply"
    private val scale get() = min(width, height) / 800f
    private val longPress = Runnable {
        if (target == 1 && !full) {
            longFired = true
            onMute?.invoke()
        }
    }

    init {
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        isClickable = true
        isLongClickable = true
    }

    fun show(phase: String, text: String, level: Float, clock: Boolean = false) {
        this.level = if (level.isFinite()) level.coerceIn(0f, 1f) else 0f
        if (this.onClock != clock) {
            onClock = clock
            val top = if (clock) 104f else 124f
            mic.set(370f, top - 30f, 430f, top + 30f)
            invalidate()
        }
        if (this.phase == phase && this.text == text) return
        if (this.phase != phase) {
            target = 0
            longFired = false
            removeCallbacks(longPress)
            smoothed = 0f
        }
        this.phase = phase
        this.text = text
        visibility = if (phase == "off") GONE else VISIBLE
        caption = null
        if (phase == "off") {
            contentDescription = null
            return
        }
        val message = text.ifBlank {
            when (phase) {
                "waiting" -> "等待唤醒"
                "connecting" -> "连接语音"
                "listening" -> "请说"
                "thinking" -> "请稍候"
                "reply" -> "收到"
                else -> "语音不可用"
            }
        }
        contentDescription = when {
            full -> "$message，轻点按钮操作"
            phase == "waiting" -> "语音待命，轻点开始说话，长按关闭麦克风"
            phase == "connecting" -> "正在连接语音"
            else -> "$message，轻点重试，长按关闭麦克风"
        }
        if (full) caption = layoutCaption(message)
        invalidate()
    }

    @Suppress("DEPRECATION") // StaticLayout.Builder requires API 23.
    private fun layoutCaption(message: String): StaticLayout {
        val value = message.trim().take(600)
        captionPaint.textSize = when {
            value.length <= 10 -> 46f
            value.length <= 30 -> 34f
            else -> 29f
        }
        fun layout(s: String) = StaticLayout(s, captionPaint, 550, Layout.Alignment.ALIGN_CENTER, 1.08f, 0f, false)
        val block = layout(value)
        if (block.height <= 178) return block
        var line = 0
        while (line + 1 < block.lineCount && block.getLineBottom(line + 1) <= 178) line++
        val start = block.getLineStart(line)
        val last = value.substring(start, block.getLineEnd(line)).trimEnd()
        val tail = TextUtils.ellipsize(last + "…", captionPaint, 548f, TextUtils.TruncateAt.END)
        return layout(value.substring(0, start) + tail)
    }

    override fun onDraw(canvas: Canvas) {
        if (phase == "off") return
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(scale, scale)
        canvas.translate(-400f, -400f)
        if (full) {
            drawResponse(canvas)
            // The waiting indicator stays static. Only animate while a visible turn is active.
            if (isShown && windowVisibility == VISIBLE) postInvalidateDelayed(40L)
        } else drawMicButton(canvas)
        canvas.restore()
    }

    private fun fill(color: Int) {
        paint.style = Paint.Style.FILL
        paint.color = color
        paint.alpha = 255
    }

    private fun stroke(color: Int, width: Float) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width
        paint.color = color
        paint.alpha = 255
    }

    private fun label(canvas: Canvas, value: String, x: Float, y: Float, size: Float, color: Int) {
        type.color = color
        type.textSize = size
        canvas.drawText(value, x, y - (type.ascent() + type.descent()) / 2f, type)
    }

    private fun drawMicButton(canvas: Canvas) {
        val color = when (phase) {
            "waiting" -> blue
            "connecting" -> 0xFFB4CBE6.toInt()
            else -> red
        }
        // 无底色、无外圈：只画小号麦克风图标
        val x = mic.centerX()
        val y = mic.centerY()
        stroke(color, 2.4f)
        if (phase == "connecting") paint.alpha = 140
        canvas.drawRoundRect(x - 4.2f, y - 10.5f, x + 4.2f, y + 3.5f, 4.2f, 4.2f, paint)
        canvas.drawArc(x - 9.5f, y - 8.5f, x + 9.5f, y + 9.5f, 0f, 180f, false, paint)
        canvas.drawLine(x, y + 9.5f, x, y + 13f, paint)
        if (phase == "error") canvas.drawLine(x - 12f, y - 11f, x + 12f, y + 11f, paint)
    }

    private fun drawResponse(canvas: Canvas) {
        val listening = phase == "listening"
        val thinking = phase == "thinking"
        val accent = if (listening) blue else if (thinking) violet else mint
        val title = if (listening) "正在聆听" else if (thinking) "正在思考" else "语音回复"
        val t = (SystemClock.uptimeMillis() % 120000L) / 1000f
        smoothed += (level - smoothed) * if (level > smoothed) .5f else .16f
        val energy = if (listening) sqrt(smoothed) else 0f
        fill(0xFF070B12.toInt())
        canvas.drawColor(paint.color)
        paint.shader = background
        canvas.drawCircle(400f, 400f, 390f, paint)
        paint.shader = null
        stroke(0xFF203549.toInt(), 2f)
        canvas.drawCircle(400f, 400f, 352f, paint)
        val heading = t * (if (thinking) 108f else 36f) % 360f
        for (i in 0..2) {
            val angle = heading + i * 120f
            val length = 58f + energy * 40f
            stroke(accent, 13f + energy * 9f)
            paint.alpha = 24
            canvas.drawArc(orbit, angle, length, false, paint)
            stroke(accent, 3.5f + energy * 2f)
            canvas.drawArc(orbit, angle, length, false, paint)
        }
        label(canvas, title, 400f, 147f, 25f, accent)
        val amplitude = if (listening) 12f + 63f * energy else if (thinking) 26f else 17f
        for (i in -19..19) {
            val envelope = 1f - abs(i) / 20f
            val ripple = sin(t * 6f - i * .47f) * sin(t * 3f + i * .73f)
            val height = 3f + amplitude * envelope * (.25f + .75f * abs(ripple))
            stroke(accent, 6.5f)
            paint.alpha = (80f + 175f * envelope).toInt()
            val x = 400f + i * 11f
            canvas.drawLine(x, 252f - height, x, 252f + height, paint)
        }
        caption?.let {
            canvas.save()
            canvas.translate(400f - it.width / 2f, 437f - it.height / 2f)
            it.draw(canvas)
            canvas.restore()
        }
        drawButton(canvas, mute, "关闭麦克风", red)
        drawButton(canvas, dismiss, if (phase == "reply") "返回" else "取消", accent)
    }

    private fun drawButton(canvas: Canvas, rect: RectF, title: String, color: Int) {
        fill(color)
        paint.alpha = 22
        canvas.drawRoundRect(rect, 35f, 35f, paint)
        stroke(color, 1.5f)
        paint.alpha = 110
        canvas.drawRoundRect(rect, 35f, 35f, paint)
        label(canvas, title, rect.centerX(), rect.centerY(), 23f, color)
    }

    private fun hit(event: MotionEvent): Int {
        if (scale <= 0f || phase == "off") return 0
        val x = (event.x - width / 2f) / scale + 400f
        val y = (event.y - height / 2f) / scale + 400f
        if (!full) return if (x in mic.left - 8f..mic.right + 8f && y in mic.top - 8f..mic.bottom + 8f) 1 else 0
        return when {
            mute.contains(x, y) -> 1
            dismiss.contains(x, y) -> 2
            else -> 0
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                target = hit(event)
                if (target == 1 && !full) {
                    longFired = false
                    removeCallbacks(longPress)
                    postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                }
                return full || target != 0
            }
            MotionEvent.ACTION_MOVE -> if (hit(event) != target) {
                target = 0
                removeCallbacks(longPress)
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                target = 0
                removeCallbacks(longPress)
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                val action = target
                target = 0
                if (action == hit(event)) when (action) {
                    1 -> if (!longFired) performClick()
                    2 -> onDismiss?.invoke()
                }
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (full) onMute?.invoke() else onListen?.invoke()
        return true
    }

    override fun performLongClick(): Boolean {
        if (!full && onMute != null) {
            onMute?.invoke()
            return true
        }
        return super.performLongClick()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (full) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (full && action == AccessibilityNodeInfo.ACTION_DISMISS) {
            onDismiss?.invoke()
            return true
        }
        return super.performAccessibilityAction(action, arguments)
    }
}
