package com.orbit.hass.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.math.min
import kotlin.math.roundToInt

/** Round-screen controls. All coordinates use the same 800 px reference as DialPagerView. */
internal class QuickSettings(context: Context) : FrameLayout(context) {
    var onVoice: () -> Unit = {}
    var onSpeech: () -> Unit = {}
    var onStandby: () -> Unit = {}
    var onPair: () -> Unit = {}
    var onDone: () -> Unit = {}

    private val unit = resources.displayMetrics.run { min(widthPixels, heightPixels) / 800f }
    private fun px(value: Int) = (value * unit).roundToInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val muted = 0xFF9AACBF.toInt()
    private val white = 0xFFF0F6FC.toInt()
    private val cyan = 0xFF84E5FF.toInt()
    private val amber = 0xFFFFBD73.toInt()
    private val backdrop = RadialGradient(400f, 292f, 580f, 0xFF1C2C40.toInt(),
        0xFF070A0E.toInt(), Shader.TileMode.CLAMP)
    private val controls = FrameLayout(context)
    private var prompt: View? = null
    private val wake = orb(Kind.WAKE, -182, -182) { onVoice() }
    private val speech = orb(Kind.SPEECH, 182, -182) { onSpeech() }
    private val standby = orb(Kind.STANDBY, -182, 182) { onStandby() }

    init {
        setWillNotDraw(false)
        addView(controls, LayoutParams(-1, -1))
        orb(Kind.PHONE, 182, 182) { onPair() }.status("扫码", false)
        orb(Kind.DONE, 0, 0) { onDone() }.status("自动保存", true)
    }

    fun update(voice: Boolean, sound: Boolean, seconds: Int) {
        wake.status(if (voice) "已开启" else "已关闭", voice)
        speech.status(if (sound) "已开启" else "已关闭", sound)
        standby.status(when (seconds) {
            0 -> "已关闭"
            30 -> "30 秒"
            else -> "${seconds / 60} 分钟"
        }, seconds > 0)
    }

    private enum class Kind(val title: String) {
        WAKE("免触唤醒"), SPEECH("语音播报"), STANDBY("时钟待机"), PHONE("手机配置"), DONE("完成")
    }

    private fun orb(kind: Kind, x: Int, y: Int, action: () -> Unit): Orb {
        val diameter = px(if (kind == Kind.DONE) 284 else 182)
        val view = Orb(context, kind)
        view.setOnClickListener { action() }
        controls.addView(view, LayoutParams(diameter, diameter, Gravity.CENTER))
        view.translationX = px(x).toFloat()
        view.translationY = px(y).toFloat()
        return view
    }

    private fun Canvas.label(value: String, y: Float, size: Float, color: Int, bold: Boolean = false) {
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.typeface = if (bold) medium else Typeface.DEFAULT
        paint.color = color
        paint.textSize = size
        drawText(value, 0f, y, paint)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.translate(width * .5f, height * .5f)
        canvas.scale(unit, unit)
        canvas.translate(-400f, -400f)
        paint.shader = backdrop
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        canvas.drawRect(0f, 0f, 800f, 800f, paint)
        paint.shader = null
        canvas.translate(400f, 400f)
        repeat(60) {
            val major = it % 5 == 0
            paint.color = if (major) 0xFF50718F.toInt() else 0xFF2C4156.toInt()
            paint.strokeWidth = if (major) 2.3f else 1.5f
            canvas.drawLine(0f, -380f, 0f, if (major) -361f else -372f, paint)
            canvas.rotate(6f)
        }
        if (prompt == null) {
            canvas.label("快捷设置", -285f, 31f, white, true)
            canvas.label("轻点圆钮切换", 311f, 20f, muted)
        }
        canvas.restore()
    }

    private inner class Orb(context: Context, val kind: Kind) : View(context) {
        private val hub = kind == Kind.DONE
        private val radius = if (hub) 140f else 89f
        private var value = ""
        private var active = false
        private val lit = RadialGradient(0f, -radius / 2, radius * 1.6f,
            0xFF255779.toInt(), 0xFF102235.toInt(), Shader.TileMode.CLAMP)
        private val dark = RadialGradient(0f, -radius / 2, radius * 1.6f,
            0xFF25384D.toInt(), 0xFF101822.toInt(), Shader.TileMode.CLAMP)

        init {
            isFocusable = true
        }

        fun status(text: String, enabled: Boolean) {
            value = text
            active = enabled
            contentDescription = "${kind.title}，$text"
            invalidate()
        }

        override fun getAccessibilityClassName() = "android.widget.Button"

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val dx = event.x - width / 2f
            val dy = event.y - height / 2f
            if (event.actionMasked == MotionEvent.ACTION_DOWN && dx * dx + dy * dy > width * width / 4f) return false
            return super.onTouchEvent(event)
        }

        override fun drawableStateChanged() {
            super.drawableStateChanged()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            canvas.save()
            canvas.translate(width / 2f, height / 2f)
            val zoom = if (isPressed) .96f * unit else unit
            canvas.scale(zoom, zoom)
            paint.style = Paint.Style.FILL
            paint.alpha = 255
            paint.shader = if (active) lit else dark
            canvas.drawCircle(0f, 0f, radius, paint)
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.8f
            paint.color = when {
                isPressed || isFocused -> white
                active -> 0xFF469FDF.toInt()
                else -> 0xFF34475D.toInt()
            }
            canvas.drawCircle(0f, 0f, radius, paint)
            paint.strokeWidth = 3.2f
            paint.color = if (active || kind == Kind.PHONE) cyan else muted
            canvas.save()
            canvas.translate(0f, if (hub) -54f else -33f)
            when (kind) {
                Kind.WAKE -> {
                    canvas.drawRoundRect(-7f, -20f, 7f, 4f, 7f, 7f, paint)
                    canvas.drawArc(-14f, -16f, 14f, 12f, 0f, 180f, false, paint)
                    canvas.drawLine(0f, 12f, 0f, 19f, paint)
                    canvas.drawLine(-6f, 19f, 6f, 19f, paint)
                }
                Kind.SPEECH -> {
                    for (i in -2..2) {
                        val h = 19f - kotlin.math.abs(i) * 6.5f
                        canvas.drawLine(i * 8f, -h, i * 8f, h, paint)
                    }
                }
                Kind.STANDBY -> {
                    canvas.drawCircle(0f, 0f, 18f, paint)
                    canvas.drawLine(0f, -11f, 0f, 0f, paint)
                    canvas.drawLine(0f, 0f, 8f, 5f, paint)
                }
                Kind.PHONE -> {
                    canvas.drawRoundRect(-12f, -19f, 12f, 19f, 4f, 4f, paint)
                    canvas.drawLine(-3f, 12f, 3f, 12f, paint)
                }
                Kind.DONE -> {
                    paint.strokeWidth = 5f
                    canvas.drawLine(-18f, 1f, -6f, 13f, paint)
                    canvas.drawLine(-6f, 13f, 18f, -12f, paint)
                }
            }
            canvas.restore()
            canvas.label(kind.title, if (hub) 18f else 14f, if (hub) 42f else 23f, white, true)
            canvas.label(value, if (hub) 62f else 46f, if (hub) 22f else 20f, if (active) cyan else muted)
            canvas.restore()
        }
    }

    fun askVoice(baseUrl: String, problem: String?, confirm: () -> Unit) {
        dismissPrompt()
        val url = baseUrl.toHttpUrlOrNull()
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        fun text(content: String, size: Int, tint: Int, gap: Int): TextView {
            val line = TextView(context).apply {
                text = content
                setTextColor(tint)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, px(size).toFloat())
                gravity = Gravity.CENTER
                includeFontPadding = false
                setLineSpacing(px(6).toFloat(), 1f)
            }
            panel.addView(line, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(gap) })
            return line
        }
        val allowed = problem == null && url != null
        text(if (allowed) "开启免触唤醒？" else "暂时无法开启", 34, white, 0)
        text(url?.host.orEmpty(), 22, cyan, 15).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        if (allowed) {
            text("退出设置后，前台和待机时使用麦克风。检测到声音就会把音频片段发给 HA 识别唤醒词，包括旁人的声音。HA 可能交给云服务处理。", 24, white, 24)
            if (url?.isHttps == false) text("局域网 HTTP 传输未加密", 22, amber, 14)
            text("请先为 HA 默认助手配置唤醒词。", 22, muted, 14)
        } else {
            text(problem ?: "请检查 HA 地址", 24, amber, 24)
        }
        val actions = LinearLayout(context).apply { gravity = Gravity.CENTER }
        fun button(title: String, primary: Boolean, action: () -> Unit) {
            val btn = TextView(context).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_PX, px(26).toFloat())
                setTextColor(if (primary) 0xFF052039.toInt() else white)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    cornerRadius = px(40).toFloat()
                    setColor(if (primary) cyan else 0xFF25384D.toInt())
                }
                setOnClickListener { if (prompt === panel && dismissPrompt()) action() }
            }
            actions.addView(btn, LinearLayout.LayoutParams(px(182), px(80)).apply {
                leftMargin = px(10)
                rightMargin = px(10)
            })
        }
        button(if (allowed) "取消" else "返回", false) {}
        if (allowed) button("同意开启", true, confirm)
        panel.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(32) })
        controls.visibility = GONE
        prompt = panel
        addView(panel, LayoutParams(px(480), -2, Gravity.CENTER))
        invalidate()
    }

    fun dismissPrompt(): Boolean {
        val panel = prompt ?: return false
        removeView(panel)
        controls.visibility = VISIBLE
        prompt = null
        invalidate()
        return true
    }
}
