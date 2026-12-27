package com.orbit.hass.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.drawable.DrawableCompat
import com.orbit.hass.R
import com.orbit.hass.data.ConnKind
import com.orbit.hass.data.EntityBindings
import com.orbit.hass.data.HassRepository
import com.orbit.hass.data.HassState
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Self-drawn 800x800 round control surface: ring, hub, four target nodes and pager pills,
 * following the 5-page design (overview / lights / climate / media / environment).
 */
class DialPagerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Listener {
        fun onOpenSettings()
        fun onToast(msg: String)
    }

    private object C {
        val BG_EDGE = 0xFF070A0E.toInt()
        val ACCENT = 0xFF3BA7FF.toInt()
        val ACCENT2 = 0xFF7CE7FF.toInt()
        val TEXT = 0xFFF2F7FC.toInt()
        val TEXT2 = 0xFF8FA1B4.toInt()
        val TEXT3 = 0xFF6F7D8C.toInt()
        val LABEL = 0xFFAEB9C6.toInt()
        val ON_LABEL = 0xFFE9F1F9.toInt()
        val GREEN = 0xFF5FD68B.toInt()
        val ORANGE = 0xFFFFB45C.toInt()
        val RED = 0xFFFF6B6B.toInt()
        val GRAY = 0xFF7D8A99.toInt()
        val LIGHT_COLORS = intArrayOf(0xFFFFB45C.toInt(), 0xFFFFD27A.toInt(), 0xFFC9A2FF.toInt(), 0xFFFFB45C.toInt())
        val WEEK = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
    }

    private data class Hit(
        val key: String,
        val centerX: Float,
        val centerY: Float,
        val rx: Float,
        val ry: Float,
        val action: () -> Unit
    ) {
        fun contains(x: Float, y: Float, slack: Float): Boolean {
            val dx = (x - centerX) / (rx * slack)
            val dy = (y - centerY) / (ry * slack)
            return dx * dx + dy * dy <= 1f
        }
    }

    private data class Pill(
        val key: String,
        val text: String,
        val iconRes: Int?,
        val active: Boolean,
        val action: () -> Unit
    )

    private data class Info(
        val key: String,
        val label: String,
        val value: String,
        val color: Int
    )

    private lateinit var repo: HassRepository
    var listener: Listener? = null

    private var u = 1f
    private var cx = 0f
    private var cy = 0f

    private var page = 0
    private var offset = 0f
    private var animator: ValueAnimator? = null
    private var pressedKey: String? = null
    private var lastSceneId: String? = null

    // 灯光页：点「N 盏已开」展开为灯光列表
    private var lightsExpanded = false
    private var lightsT = 0f
    private var lightsAnim: ValueAnimator? = null

    // 温控页：当前选中的空调/水暖毯在 climateItems() 里的下标
    private var climateIndex = 0

    private var hits: List<Hit> = emptyList()
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var longPressAction: (() -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private val longPressRunnable = Runnable {
        val a = longPressAction
        endPress()
        a?.invoke()
        invalidate()
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val tfLight = Typeface.create("sans-serif-light", Typeface.NORMAL)
    private val tfMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val tfRegular = Typeface.create("sans-serif", Typeface.NORMAL)
    private val tfBold = Typeface.create("sans-serif", Typeface.BOLD)
    private val iconCache = HashMap<Int, Drawable>()
    private val path = Path()

    init {
        // 不用硬件层缓存：这台设备（Android 5.1）上硬件层 + saveLayerAlpha 翻页会留下上一帧残影。
        setLayerType(LAYER_TYPE_NONE, null)
        isClickable = true
    }

    fun attach(repository: HassRepository, l: Listener) {
        repo = repository
        listener = l
        invalidate()
    }

    fun setPage(target: Int, animate: Boolean = true) {
        val t = floorMod(target, PAGES)
        if (t == page && animator?.isRunning != true) return
        if (t != page) collapseLightsImmediate()
        val from = offset
        var to = t.toFloat()
        val diff = to - from
        if (diff > PAGES / 2f) to -= PAGES
        if (diff < -PAGES / 2f) to += PAGES
        page = t
        // 先摘掉旧动画再 cancel：旧动画的 onAnimationEnd 里看到 animator !== animation 就不会把
        // offset 直接跳到终点，否则快速连续切换时会先闪一下目标页再弹回中间位置（残留上一屏）。
        val old = animator
        animator = null
        old?.cancel()
        if (!animate) {
            offset = t.toFloat()
            hits = emptyList()
            invalidate()
            return
        }
        val anim = ValueAnimator.ofFloat(from, to)
        anim.duration = 260
        anim.interpolator = DecelerateInterpolator()
        anim.addUpdateListener {
            offset = it.animatedValue as Float
            invalidate()
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (animator === animation) {
                    offset = page.toFloat()
                    animator = null
                    invalidate()
                }
            }
        })
        animator = anim
        anim.start()
    }

    fun handleBack(): Boolean {
        if (lightsExpanded) {
            setLightsExpanded(false)
            return true
        }
        if (page != 0) {
            setPage(0)
            return true
        }
        return false
    }

    private fun setLightsExpanded(open: Boolean) {
        if (lightsExpanded == open) return
        lightsExpanded = open
        val from = lightsT
        val to = if (open) 1f else 0f
        if (abs(from - to) < 0.001f) {
            lightsT = to
            invalidate()
            return
        }
        val old = lightsAnim
        lightsAnim = null
        old?.cancel()
        val anim = ValueAnimator.ofFloat(from, to)
        anim.duration = 200
        anim.interpolator = DecelerateInterpolator()
        anim.addUpdateListener {
            lightsT = it.animatedValue as Float
            invalidate()
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (lightsAnim === animation) {
                    lightsT = to
                    lightsAnim = null
                    invalidate()
                }
            }
        })
        lightsAnim = anim
        anim.start()
    }

    private fun collapseLightsImmediate() {
        val old = lightsAnim
        lightsAnim = null
        old?.cancel()
        lightsExpanded = false
        lightsT = 0f
    }

    // ---------------------------------------------------------------- touch

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!::repo.isInitialized) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragging = false
                val hit = hits.firstOrNull { it.contains(event.x, event.y, 1.08f) }
                if (hit != null) {
                    pressedKey = hit.key
                    longPressAction = longPressFor(hit)
                    if (longPressAction != null) handler.postDelayed(longPressRunnable, 480)
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                val dy = event.y - downY
                if (pressedKey != null && hypot(dx, dy) > dm(12f)) cancelPress()
                if (pressedKey == null && abs(dx) > dm(16f) && abs(dx) > abs(dy)) dragging = true
            }
            MotionEvent.ACTION_UP -> {
                val dx = event.x - downX
                val key = pressedKey
                if (key != null) {
                    val hit = hits.firstOrNull { it.key == key }
                    if (hit != null && hit.contains(event.x, event.y, 1.25f)) hit.action()
                } else if (dragging && abs(dx) > dm(34f)) {
                    setPage(page + if (dx < 0) 1 else -1)
                }
                dragging = false
                endPress()
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                endPress()
                invalidate()
            }
        }
        return true
    }

    private fun cancelPress() {
        handler.removeCallbacks(longPressRunnable)
        pressedKey = null
        longPressAction = null
        invalidate()
    }

    private fun endPress() {
        handler.removeCallbacks(longPressRunnable)
        pressedKey = null
        longPressAction = null
    }

    private fun longPressFor(hit: Hit): (() -> Unit)? {
        if (hit.key == "hub" || hit.key == "chip") return { listener?.onOpenSettings() }
        if (page == 1 && hit.key.startsWith("n")) {
            val idx = hit.key.removePrefix("n").toIntOrNull() ?: return null
            return {
                val id = repo.bindings.value.lights.getOrNull(idx)
                val st = id?.let { repo.states.value[it] }
                if (st != null) cycleBrightness(st) else listener?.onOpenSettings()
            }
        }
        if (page == 1 && hit.key.startsWith("r")) {
            val idx = hit.key.removePrefix("r").toIntOrNull() ?: return null
            return {
                val id = repo.bindings.value.lights.getOrNull(idx)
                val st = id?.let { repo.states.value[it] }
                if (st != null) cycleBrightness(st)
            }
        }
        return null
    }

    // ------------------------------------------------------------- geometry

    private fun dm(v: Float): Float = v * u

    private fun argb(alpha: Float, color: Int): Int =
        (color and 0x00FFFFFF) or ((alpha * 255f).toInt().coerceIn(0, 255) shl 24)

    private fun floorMod(a: Int, m: Int): Int {
        val r = a % m
        return if (r < 0) r + m else r
    }

    private fun icon(res: Int): Drawable? {
        iconCache[res]?.let { return it }
        val d = AppCompatResources.getDrawable(context, res)
        if (d != null) iconCache[res] = d
        return d
    }

    // ---------------------------------------------------------------- paint

    private fun setText(size: Float, color: Int, spacingEm: Float = 0f, weight: Int = 0) {
        textPaint.textSize = size
        textPaint.color = color
        textPaint.letterSpacing = spacingEm
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = when (weight) {
            1 -> tfMedium
            2 -> tfBold
            3 -> tfLight
            else -> tfRegular
        }
    }

    private fun drawCentered(canvas: Canvas, text: String, centerX: Float, baseline: Float, maxW: Float) {
        textPaint.textAlign = Paint.Align.CENTER
        val t = if (textPaint.measureText(text) > maxW) {
            TextUtils.ellipsize(text, textPaint, maxW, TextUtils.TruncateAt.END).toString()
        } else {
            text
        }
        canvas.drawText(t, centerX, baseline, textPaint)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 10f || h < 10f || !::repo.isInitialized) return
        u = min(w, h) / 800f
        cx = w / 2f
        cy = h / 2f

        drawBackground(canvas, w, h)
        drawTicks(canvas)

        val states = repo.states.value
        val b = repo.bindings.value
        val animating = animator?.isRunning == true || lightsAnim?.isRunning == true
        val collecting = !animating && abs(offset - page) < 0.002f
        val newHits = ArrayList<Hit>()

        val lo = floor(offset).toInt()
        for (p in intArrayOf(lo, lo + 1)) {
            val d = p - offset
            if (abs(d) >= 1f) continue
            val alpha = (1f - abs(d)).coerceIn(0f, 1f)
            canvas.save()
            canvas.translate(d * w * 0.06f, 0f)
            var layered = false
            if (alpha < 0.999f) {
                canvas.saveLayerAlpha(0f, 0f, w, h, (alpha * 255f).toInt())
                layered = true
            }
            drawPage(canvas, floorMod(p, PAGES), states, b, collecting && p == page, newHits)
            if (layered) canvas.restore()
            canvas.restore()
        }

        // 翻页动画进行中箭头/页点/顶部胶囊照常可点，快速连点不会被吞掉。
        val clickable = collecting || animating
        drawOverlays(canvas, states, b, clickable, newHits)
        if (clickable) hits = newHits else hits = emptyList()
    }

    private fun drawBackground(canvas: Canvas, w: Float, h: Float) {
        fill.style = Paint.Style.FILL
        fill.shader = null
        fill.color = C.BG_EDGE
        canvas.drawRect(0f, 0f, w, h, fill)

        val m = min(w, h)
        fill.shader = RadialGradient(
            cx, cy - m * 0.10f, m * 0.78f,
            intArrayOf(0xFF1B2330.toInt(), 0xFF0E131A.toInt(), 0xFF070A0E.toInt()),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fill)

        fill.shader = RadialGradient(
            cx, cy - dm(290f), dm(280f),
            intArrayOf(0x1A5A96FF, 0x00000000),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fill)
        fill.shader = null
    }

    private fun drawTicks(canvas: Canvas) {
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeCap = Paint.Cap.ROUND
        for (i in 0 until 60) {
            val deg = i * 6f - 90f
            val major = i % 5 == 0
            val a = Math.toRadians(deg.toDouble())
            val r1 = dm(if (major) 358f else 370f)
            val r2 = dm(380f)
            val c = cos(a).toFloat()
            val s = sin(a).toFloat()
            stroke.strokeWidth = dm(if (major) 2f else 1f)
            stroke.color = if (major) 0x29FFFFFF else 0x12FFFFFF
            canvas.drawLine(cx + r1 * c, cy + r1 * s, cx + r2 * c, cy + r2 * s, stroke)
        }
    }

    private fun drawPage(
        canvas: Canvas,
        p: Int,
        states: Map<String, HassState>,
        b: EntityBindings,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        when (p) {
            0 -> drawOverview(canvas, states, b, collect, out)
            1 -> drawLights(canvas, states, b, collect, out)
            2 -> drawClimate(canvas, states, b, collect, out)
            3 -> drawMedia(canvas, states, b, collect, out)
            else -> drawEnv(canvas, states, b, collect, out)
        }
    }

    private fun drawHubBase(canvas: Canvas) {
        val r = dm(144f)
        fill.style = Paint.Style.FILL
        fill.shader = RadialGradient(
            cx, cy, r * 1.55f,
            intArrayOf(0x1F5A96FF, 0x00000000),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r * 1.55f, fill)
        fill.shader = RadialGradient(
            cx, cy - r * 0.36f, r * 1.9f,
            intArrayOf(0x3D4A76AC, 0xB8121820.toInt()),
            floatArrayOf(0f, 0.72f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, fill)
        fill.shader = null
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.color = 0x12FFFFFF
        stroke.strokeWidth = dm(1.1f)
        canvas.drawCircle(cx, cy, r, stroke)
    }

    private fun drawDivider(canvas: Canvas, y: Float) {
        fill.shader = null
        fill.style = Paint.Style.FILL
        fill.color = 0x1AFFFFFF
        canvas.drawRect(cx - dm(36f), y - dm(0.5f), cx + dm(36f), y + dm(0.5f), fill)
    }

    private fun drawEnvRow(canvas: Canvas, left: String, right: String, baseline: Float) {
        setText(dm(21.6f), 0xFFE9F1F9.toInt())
        val w1 = textPaint.measureText(left)
        setText(dm(13f), 0xFF7F8F9F.toInt(), 0.02f)
        val w2 = textPaint.measureText(right)
        val gap = dm(10f)
        val start = cx - (w1 + gap + w2) / 2f
        setText(dm(21.6f), 0xFFE9F1F9.toInt())
        canvas.drawText(left, start + w1 / 2f, baseline, textPaint)
        setText(dm(13f), 0xFF7F8F9F.toInt(), 0.02f)
        canvas.drawText(right, start + w1 + gap + w2 / 2f, baseline + dm(1f), textPaint)
    }

    private fun drawNode(
        canvas: Canvas,
        key: String,
        centerX: Float,
        centerY: Float,
        color: Int,
        label: String,
        status: String,
        active: Boolean,
        iconRes: Int?,
        info: Boolean = false,
        value: String = "",
        action: (() -> Unit)? = null,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        val radius = dm(69.6f)
        val rr = if (pressedKey == key) radius * 0.955f else radius
        fill.style = Paint.Style.FILL
        if (active) {
            fill.shader = RadialGradient(
                centerX, centerY, rr * 1.72f,
                intArrayOf(argb(0.30f, color), argb(0.08f, color), 0x00000000),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(centerX, centerY, rr * 1.72f, fill)
            fill.shader = RadialGradient(
                centerX, centerY - rr * 0.45f, rr * 1.95f,
                intArrayOf(argb(0.26f, color), 0x0BFFFFFF),
                floatArrayOf(0f, 0.72f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(centerX, centerY, rr, fill)
        } else {
            fill.shader = null
            fill.color = 0x0BFFFFFF
            canvas.drawCircle(centerX, centerY, rr, fill)
        }
        fill.shader = null
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.color = if (active) argb(0.46f, color) else 0x14FFFFFF
        stroke.strokeWidth = dm(1.2f)
        canvas.drawCircle(centerX, centerY, rr, stroke)

        if (info) {
            setText(dm(14.4f), 0xFF8D9CAB.toInt(), 0.04f)
            drawCentered(canvas, label, centerX, centerY - dm(10f), rr * 1.5f)
            setText(dm(24f), color)
            drawCentered(canvas, value, centerX, centerY + dm(24f), rr * 1.5f)
        } else {
            if (iconRes != null) {
                val d = icon(iconRes)
                if (d != null) {
                    DrawableCompat.setTint(d, if (active) color else argb(0.72f, 0xFF93A1B0.toInt()))
                    val isz = dm(36f).roundToInt()
                    val top = (centerY - dm(20f) - isz / 2f).roundToInt()
                    d.setBounds((centerX - isz / 2f).roundToInt(), top, (centerX + isz / 2f).roundToInt(), top + isz)
                    d.draw(canvas)
                }
            }
            setText(dm(14.4f), if (active) C.ON_LABEL else C.LABEL, 0.04f)
            drawCentered(canvas, label, centerX, centerY + dm(12f), rr * 1.55f)
            setText(dm(11.6f), if (active) color else C.TEXT3, 0.04f)
            drawCentered(canvas, status, centerX, centerY + dm(29f), rr * 1.55f)
        }

        if (collect && action != null) {
            out.add(Hit(key, centerX, centerY, radius * 1.1f, radius * 1.1f, action))
        }
    }

    private fun drawPills(canvas: Canvas, pills: List<Pill>, collect: Boolean, out: MutableList<Hit>) {
        if (pills.isEmpty()) return
        val y = cy + dm(288f)
        val h = dm(34f)
        val padH = dm(16f)
        val iconSz = dm(16f)
        val gap = dm(6f)
        val fontSz = dm(13.6f)
        setText(fontSz, 0, 0.04f)
        val widths = pills.map { p ->
            padH * 2 + (if (p.iconRes != null) iconSz + gap else 0f) + textPaint.measureText(p.text)
        }
        val total = widths.sum() + dm(11.2f) * (pills.size - 1)
        var x = cx - total / 2f
        pills.forEachIndexed { i, p ->
            val w = widths[i]
            val pressed = pressedKey == p.key
            val hh = if (pressed) h * 0.94f else h
            val rect = RectF(x, y - hh / 2f, x + w, y + hh / 2f)
            fill.shader = null
            fill.style = Paint.Style.FILL
            fill.color = if (p.active) argb(0.16f, C.ACCENT) else 0x0BFFFFFF
            canvas.drawRoundRect(rect, hh / 2f, hh / 2f, fill)
            stroke.shader = null
            stroke.style = Paint.Style.STROKE
            stroke.color = if (p.active) argb(0.5f, C.ACCENT) else 0x14FFFFFF
            stroke.strokeWidth = dm(1.2f)
            canvas.drawRoundRect(rect, hh / 2f, hh / 2f, stroke)

            var tx = x + padH
            if (p.iconRes != null) {
                val d = icon(p.iconRes)
                if (d != null) {
                    DrawableCompat.setTint(d, if (p.active) 0xFFDCEFFF.toInt() else 0xFF8F9DAC.toInt())
                    d.setBounds(
                        tx.roundToInt(), (y - iconSz / 2f).roundToInt(),
                        (tx + iconSz).roundToInt(), (y + iconSz / 2f).roundToInt()
                    )
                    d.draw(canvas)
                }
                tx += iconSz + gap
            }
            setText(fontSz, if (p.active) 0xFFDCEFFF.toInt() else 0xFF8F9DAC.toInt(), 0.04f)
            textPaint.textAlign = Paint.Align.LEFT
            val fm = textPaint.fontMetrics
            canvas.drawText(p.text, tx, y - (fm.ascent + fm.descent) / 2f, textPaint)
            textPaint.textAlign = Paint.Align.CENTER

            if (collect) out.add(Hit(p.key, x + w / 2f, y, w / 2f + dm(4f), h / 2f + dm(6f), p.action))
            x += w + dm(11.2f)
        }
    }

    // ---------------------------------------------------------------- pages

    private fun drawOverview(
        canvas: Canvas,
        states: Map<String, HassState>,
        b: EntityBindings,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        val lights = lightsOf(b, states)
        val mainLight = lights[0]
        val cover = b.cover?.let { states[it] }
        val media = b.mediaPlayer?.let { states[it] }

        drawHubBase(canvas)

        val cal = Calendar.getInstance()
        val time = String.format(Locale.US, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
        val week = C.WEEK[cal.get(Calendar.DAY_OF_WEEK) - 1]
        val date = "${cal.get(Calendar.MONTH) + 1}月${cal.get(Calendar.DAY_OF_MONTH)}日 $week"

        setText(dm(14f), C.TEXT2, 0.3f)
        drawCentered(canvas, b.roomName.ifBlank { "客厅" }, cx, cy - dm(72f), dm(220f))
        setText(dm(72f), C.TEXT, 0.02f, 3)
        drawCentered(canvas, time, cx, cy + dm(2f), dm(250f))
        setText(dm(15.6f), 0xFF93A3B4.toInt(), 0.06f)
        drawCentered(canvas, date, cx, cy + dm(34f), dm(240f))
        drawDivider(canvas, cy + dm(48f))
        drawEnvRow(canvas, tempText(states, b), "湿度 ${humidityText(states, b)}", cy + dm(72f))

        val xL = cx - dm(167.2f)
        val xR = cx + dm(167.2f)
        val yT = cy - dm(167.2f)
        val yB = cy + dm(167.2f)

        // main light
        drawNode(
            canvas, "n0", xL, yT, C.LIGHT_COLORS[0], mainLight?.friendlyName ?: "主灯",
            if (mainLight == null) "未绑定" else lightStatus(mainLight), mainLight?.state == "on",
            R.drawable.ic_light,
            action = { if (mainLight != null) toggleLight(mainLight) else listener?.onOpenSettings() },
            collect = collect, out = out
        )

        // thermostats: aggregate all bound ACs + blankets; tapping jumps to the climate page
        val thermoIds = b.climateIds()
        val thermoStates = thermoIds.mapNotNull { states[it] }
        val hasAc = thermoIds.any { !EntityBindings.isBlanket(states[it]) }
        val hasBlanket = thermoIds.any { EntityBindings.isBlanket(states[it]) }
        val thermoTitle = if (hasAc && hasBlanket) "温控" else if (hasBlanket && !hasAc) "水暖毯" else "空调"
        val running = thermoStates.filter { it.state != "off" && it.state != "unavailable" && it.state != "unknown" }
        val thermoOn = running.isNotEmpty()
        val thermoStatus = when {
            thermoIds.isEmpty() -> "未绑定"
            thermoIds.size == 1 -> {
                val only = states[thermoIds[0]]
                when {
                    only == null || only.state == "unavailable" -> "离线"
                    only.state == "off" -> "已关"
                    EntityBindings.isBlanket(only) -> "加热 ${targetTempText(only)}"
                    else -> "${modeName(only.state)} ${targetTempText(only)}"
                }
            }
            running.isEmpty() -> "全部已关"
            else -> "${running.size}/${thermoIds.size} 运行"
        }
        val thermoColor = when {
            !thermoOn -> 0xFF5CC8FF.toInt()
            running.any { !EntityBindings.isBlanket(it) } -> 0xFF5CC8FF.toInt()
            else -> modeColor("heat")
        }
        drawNode(
            canvas, "n1", xR, yT, thermoColor, thermoTitle, thermoStatus, thermoOn,
            R.drawable.ic_ac,
            action = { if (thermoIds.isNotEmpty()) setPage(2) else listener?.onOpenSettings() },
            collect = collect, out = out
        )

        // curtain
        val coverOpen = cover?.state == "open" || cover?.state == "opening"
        val coverPos = cover?.attrNumber("current_position")?.roundToInt()?.coerceIn(0, 100)
        val coverStatus = when {
            cover == null -> "未绑定"
            coverOpen -> "开 · ${coverPos ?: 100}%"
            else -> "已合"
        }
        drawNode(
            canvas, "n2", xL, yB, 0xFF9D8CFF.toInt(), "窗帘", coverStatus, coverOpen, R.drawable.ic_curtain,
            action = { if (cover != null) toggleCover(cover, coverOpen) else listener?.onOpenSettings() },
            collect = collect, out = out
        )

        // speaker
        drawNode(
            canvas, "n3", xR, yB, C.GREEN, "音箱", mediaStatus(media), media?.state == "playing", R.drawable.ic_speaker,
            action = { if (media != null) repo.callService("media_player", "media_play_pause", media.entityId) else listener?.onOpenSettings() },
            collect = collect, out = out
        )

        // scenes
        val sceneIcons = intArrayOf(R.drawable.ic_home, R.drawable.ic_movie, R.drawable.ic_sleep)
        val scenePills = ArrayList<Pill>()
        b.scenes.forEachIndexed { i, id ->
            if (id != null) {
                val st = states[id]
                val nm = (st?.friendlyName ?: id.substringAfter('.')).take(5)
                scenePills.add(Pill("s$i", nm, sceneIcons[i % 3], id == lastSceneId) {
                    lastSceneId = id
                    repo.callService("scene", "turn_on", id)
                })
            }
        }
        drawPills(canvas, scenePills, collect, out)
    }

    private fun drawLights(
        canvas: Canvas,
        states: Map<String, HassState>,
        b: EntityBindings,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        val lights = lightsOf(b, states)
        val bound = lights.filterNotNull()
        val onLights = bound.filter { it.state == "on" }
        val avg = if (onLights.isEmpty()) 0 else onLights.map { lightPct(it) }.average().roundToInt()

        if (lightsExpanded || lightsT > 0.001f) {
            drawLightsPanel(canvas, states, b, collect, out)
        } else {
            drawHubBase(canvas)
            setText(dm(14f), C.TEXT2, 0.3f)
            drawCentered(canvas, "灯光", cx, cy - dm(56f), dm(220f))
            setText(dm(43f), C.TEXT, 0.02f, 3)
            drawCentered(canvas, if (bound.isEmpty()) "未绑定" else "${onLights.size} 盏已开", cx, cy - dm(4f), dm(250f))
            drawDivider(canvas, cy + dm(22f))
            setText(dm(13f), 0xFF7F8F9F.toInt(), 0.04f)
            drawCentered(canvas, if (onLights.isEmpty()) "平均亮度 —" else "平均亮度 $avg%", cx, cy + dm(48f), dm(230f))
            setText(dm(11.6f), C.TEXT3, 0.08f)
            drawCentered(canvas, "轻点展开", cx, cy + dm(76f), dm(200f))

            val xs = floatArrayOf(cx - dm(167.2f), cx + dm(167.2f), cx - dm(167.2f), cx + dm(167.2f))
            val ys = floatArrayOf(cy - dm(167.2f), cy - dm(167.2f), cy + dm(167.2f), cy + dm(167.2f))
            for (i in 0 until 4) {
                val st = lights[i]
                val status = when {
                    st != null -> lightStatus(st)
                    b.lights.getOrNull(i) == null -> "未绑定"
                    else -> "不可用"
                }
                drawNode(
                    canvas, "n$i", xs[i], ys[i], C.LIGHT_COLORS[i],
                    st?.friendlyName ?: "灯光 ${i + 1}", status, st?.state == "on", R.drawable.ic_light,
                    action = { if (st != null) toggleLight(st) else listener?.onOpenSettings() },
                    collect = collect, out = out
                )
            }
        }

        val ids = bound.map { it.entityId }
        drawPills(
            canvas,
            listOf(
                Pill("p0", "全部打开", null, false) {
                    if (ids.isEmpty()) listener?.onToast("没有可用的灯光")
                    else repo.callService("light", "turn_on", null, mapOf("entity_id" to ids))
                },
                Pill("p1", "全部关闭", null, false) {
                    if (ids.isEmpty()) listener?.onToast("没有可用的灯光")
                    else repo.callService("light", "turn_off", null, mapOf("entity_id" to ids))
                }
            ),
            collect, out
        )
    }

    /** 灯光页展开态：居中的灯光列表卡片（名称 / 状态 / 开关），轻点行切换，长按调亮度。 */
    private fun drawLightsPanel(
        canvas: Canvas,
        states: Map<String, HassState>,
        b: EntityBindings,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        val rows = b.lights.mapIndexedNotNull { i, id -> if (id == null) null else Triple(i, id, states[id]) }
        val onCount = rows.count { it.third?.state == "on" }

        val panelW = dm(408f)
        val headerH = dm(60f)
        val rowH = dm(66f)
        val rowGap = dm(8f)
        val footerH = dm(42f)
        val bodyH = if (rows.isEmpty()) dm(84f) else rows.size * rowH + (rows.size - 1) * rowGap
        val totalH = headerH + bodyH + footerH

        val sc = 0.94f + 0.06f * lightsT
        canvas.save()
        canvas.scale(sc, sc, cx, cy)

        val left = cx - panelW / 2f
        val right = cx + panelW / 2f
        val top = cy - totalH / 2f
        val bottom = cy + totalH / 2f
        val card = RectF(left, top, right, bottom)

        fill.style = Paint.Style.FILL
        fill.shader = LinearGradient(cx, top, cx, bottom, 0xFF1A2433.toInt(), 0xFF0D141E.toInt(), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(card, dm(36f), dm(36f), fill)
        fill.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.shader = null
        stroke.color = 0x26FFFFFF
        stroke.strokeWidth = dm(1.2f)
        canvas.drawRoundRect(card, dm(36f), dm(36f), stroke)

        // header: 灯光 · N 盏已开
        val hx = left + dm(26f)
        val headerBase = top + dm(37f)
        setText(dm(15.2f), C.ON_LABEL, 0.05f, 1)
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(if (rows.isEmpty()) "灯光 · 未绑定" else "灯光 · $onCount 盏已开", hx, headerBase, textPaint)
        textPaint.textAlign = Paint.Align.CENTER

        // 收起 pill
        val cpW = dm(64f)
        val cpH = dm(30f)
        val cp = RectF(right - dm(20f) - cpW, top + dm(15f), right - dm(20f), top + dm(15f) + cpH)
        fill.style = Paint.Style.FILL
        fill.color = if (pressedKey == "collapse") 0x24FFFFFF else 0x0FFFFFFF
        canvas.drawRoundRect(cp, cpH / 2f, cpH / 2f, fill)
        stroke.color = 0x22FFFFFF
        stroke.strokeWidth = dm(1f)
        canvas.drawRoundRect(cp, cpH / 2f, cpH / 2f, stroke)
        setText(dm(12.8f), 0xFFB9C6D4.toInt(), 0.04f)
        val cfm = textPaint.fontMetrics
        canvas.drawText("收起", cp.centerX(), cp.centerY() - (cfm.ascent + cfm.descent) / 2f, textPaint)
        if (collect) {
            out.add(Hit("collapse", cp.centerX(), cp.centerY(), cp.width() / 2f + dm(5f), cpH / 2f + dm(7f)) {
                setLightsExpanded(false)
            })
        }

        var y = top + headerH
        if (rows.isEmpty()) {
            setText(dm(14.4f), C.TEXT3, 0.04f)
            drawCentered(canvas, "还没有绑定灯光", cx, y + bodyH / 2f, panelW - dm(48f))
        } else {
            rows.forEach { (slot, id, st) ->
                val color = C.LIGHT_COLORS[slot % C.LIGHT_COLORS.size]
                val on = st?.state == "on"
                val rowRect = RectF(left + dm(18f), y, right - dm(18f), y + rowH)
                val pressed = pressedKey == "r$slot"

                fill.style = Paint.Style.FILL
                fill.color = when {
                    on -> argb(if (pressed) 0.17f else 0.09f, color)
                    pressed -> 0x16FFFFFF
                    else -> 0x0AFFFFFF
                }
                canvas.drawRoundRect(rowRect, dm(22f), dm(22f), fill)
                stroke.color = if (on) argb(0.34f, color) else 0x12FFFFFF
                stroke.strokeWidth = dm(1.1f)
                canvas.drawRoundRect(rowRect, dm(22f), dm(22f), stroke)

                val rcy = rowRect.centerY()
                // 左侧图标气泡
                val ix = rowRect.left + dm(34f)
                fill.style = Paint.Style.FILL
                fill.color = if (on) argb(0.20f, color) else 0x12FFFFFF
                canvas.drawCircle(ix, rcy, dm(19f), fill)
                val d = icon(R.drawable.ic_light)
                if (d != null) {
                    DrawableCompat.setTint(d, if (on) color else 0xFF93A1B0.toInt())
                    val isz = dm(22f).roundToInt()
                    d.setBounds(
                        (ix - isz / 2f).roundToInt(), (rcy - isz / 2f).roundToInt(),
                        (ix + isz / 2f).roundToInt(), (rcy + isz / 2f).roundToInt()
                    )
                    d.draw(canvas)
                }

                // 名称 + 状态
                val tx = rowRect.left + dm(64f)
                val textMax = (rowRect.right - dm(76f)) - tx
                val nm = st?.friendlyName ?: "灯光 ${slot + 1}"
                setText(dm(15.2f), if (on) C.ON_LABEL else C.LABEL, 0.02f, if (on) 1 else 0)
                textPaint.textAlign = Paint.Align.LEFT
                if (textPaint.measureText(nm) > textMax) {
                    canvas.drawText(TextUtils.ellipsize(nm, textPaint, textMax, TextUtils.TruncateAt.END).toString(), tx, rcy - dm(3f), textPaint)
                } else {
                    canvas.drawText(nm, tx, rcy - dm(3f), textPaint)
                }
                val usable = st != null && st.state != "unavailable" && st.state != "unknown"
                setText(dm(12.4f), if (on) color else C.TEXT3, 0.04f)
                textPaint.textAlign = Paint.Align.LEFT
                val status = when {
                    st == null || id.isBlank() -> "不可用"
                    !usable -> "不可用"
                    else -> lightStatus(st)
                }
                canvas.drawText(status, tx, rcy + dm(16f), textPaint)
                textPaint.textAlign = Paint.Align.CENTER

                // 右侧开关
                val swW = dm(48f)
                val swH = dm(26f)
                val sw = RectF(rowRect.right - dm(18f) - swW, rcy - swH / 2f, rowRect.right - dm(18f), rcy + swH / 2f)
                fill.style = Paint.Style.FILL
                fill.color = if (on) argb(0.88f, color) else 0x22FFFFFF
                canvas.drawRoundRect(sw, swH / 2f, swH / 2f, fill)
                stroke.color = if (on) 0x00FFFFFF else 0x26FFFFFF
                stroke.strokeWidth = dm(1f)
                canvas.drawRoundRect(sw, swH / 2f, swH / 2f, stroke)
                fill.color = if (on) 0xFF0B111A.toInt() else 0xFF8FA1B4.toInt()
                val knobX = if (on) sw.right - swH / 2f else sw.left + swH / 2f
                canvas.drawCircle(knobX, sw.centerY(), dm(10.5f), fill)

                if (collect) {
                    out.add(Hit("r$slot", rowRect.centerX(), rowRect.centerY(), rowRect.width() / 2f, rowRect.height() / 2f) {
                        toggleLightSlot(slot)
                    })
                }
                y += rowH + rowGap
            }
        }

        setText(dm(11.8f), C.TEXT3, 0.06f)
        drawCentered(canvas, "轻点切换 · 长按调节亮度", cx, bottom - dm(18f), panelW - dm(60f))

        canvas.restore()
    }

    private fun toggleLightSlot(slot: Int) {
        val id = repo.bindings.value.lights.getOrNull(slot) ?: return
        val st = repo.states.value[id]
        repo.callService("light", if (st?.state == "on") "turn_off" else "turn_on", id)
    }

    private fun drawClimate(
        canvas: Canvas,
        states: Map<String, HassState>,
        b: EntityBindings,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        val items = climateItems(b, states)
        if (items.isNotEmpty()) climateIndex = climateIndex.coerceIn(0, items.size - 1) else climateIndex = 0
        val item = items.getOrNull(climateIndex)
        val climate = item?.id?.let { states[it] }
        val blanket = item != null && (climate?.let { EntityBindings.isBlanket(it) } ?: item.blanket)
        val mode = climate?.state ?: "off"
        val offline = item != null && (climate == null || climate.state == "unavailable" || climate.state == "unknown")
        val target = climate?.attrNumber("temperature")
        val kindName = if (blanket) "水暖毯" else "空调"

        drawHubBase(canvas)

        // 顶部设备切换条：‹ 空调 1/3 ›（多台时才显示）
        if (items.size > 1) {
            val kindOf = { x: ClimateItem -> states[x.id]?.let { EntityBindings.isBlanket(it) } ?: x.blanket }
            val total = items.count { kindOf(it) == blanket }
            val rank = items.take(climateIndex + 1).count { kindOf(it) == blanket }
            val swY = cy - dm(103f)
            val ar = dm(15f)
            for (dir in intArrayOf(-1, 1)) {
                val bx = cx + dir * dm(86f)
                val key = if (dir < 0) "cprev" else "cnext"
                val down = pressedKey == key
                fill.shader = null
                fill.style = Paint.Style.FILL
                fill.color = if (down) 0x22FFFFFF else 0x10FFFFFF
                canvas.drawCircle(bx, swY, ar, fill)
                stroke.shader = null
                stroke.style = Paint.Style.STROKE
                stroke.color = 0x1FFFFFFF
                stroke.strokeWidth = dm(1f)
                canvas.drawCircle(bx, swY, ar, stroke)
                val ic = icon(if (dir < 0) R.drawable.ic_chevron_left else R.drawable.ic_chevron_right)
                if (ic != null) {
                    DrawableCompat.setTint(ic, 0xFFB9C6D4.toInt())
                    val s = dm(15f)
                    ic.setBounds((bx - s / 2f).roundToInt(), (swY - s / 2f).roundToInt(), (bx + s / 2f).roundToInt(), (swY + s / 2f).roundToInt())
                    ic.draw(canvas)
                }
                if (collect) {
                    out.add(Hit(key, bx, swY, ar + dm(12f), ar + dm(12f)) { stepClimate(dir) })
                }
            }
            setText(dm(12.8f), C.TEXT2, 0.08f)
            textPaint.textAlign = Paint.Align.CENTER
            val fm = textPaint.fontMetrics
            canvas.drawText("$kindName $rank/$total", cx, swY - (fm.ascent + fm.descent) / 2f, textPaint)
        }

        // 标题：类型 · 设备名（过长省略）
        setText(dm(14f), C.TEXT2, 0.15f)
        val title = if (item == null) "温控 · 未绑定" else "$kindName · ${climate?.friendlyName ?: item.id}"
        drawEllipsizedCentered(canvas, title, cy - dm(66f), dm(250f))

        if (item == null) {
            setText(dm(40f), C.TEXT3, 0f, 2)
            drawCentered(canvas, "未绑定", cx, cy + dm(8f), dm(250f))
        } else if (offline) {
            setText(dm(46f), C.TEXT3, 0f, 2)
            drawCentered(canvas, if (climate == null) "不可用" else "离线", cx, cy + dm(8f), dm(250f))
        } else if (target == null) {
            setText(dm(50f), C.TEXT, 0f, 3)
            drawCentered(canvas, "--", cx, cy + dm(6f), dm(250f))
        } else {
            val num = fmtTemp(target)
            val unit = "°C"
            setText(dm(85f), C.TEXT, 0f, 3)
            val wNum = textPaint.measureText(num)
            setText(dm(28f), 0xFF9FB0C2.toInt())
            val wUnit = textPaint.measureText(unit)
            val gap = dm(4f)
            val startX = cx - (wNum + gap + wUnit) / 2f
            setText(dm(85f), C.TEXT, 0f, 3)
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(num, startX, cy + dm(10f), textPaint)
            setText(dm(28f), 0xFF9FB0C2.toInt())
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(unit, startX + wNum + gap, cy + dm(10f), textPaint)
            textPaint.textAlign = Paint.Align.CENTER
        }

        drawDivider(canvas, cy + dm(40f))
        if (item == null) {
            drawEnvRow(canvas, "房间温控", "未绑定", cy + dm(64f))
        } else if (blanket) {
            if (offline) {
                drawEnvRow(canvas, "当前 --", "预设 --", cy + dm(64f))
            } else {
                val cur = climate?.attrNumber("current_temperature")?.let { "${fmtTemp(it)}°C" } ?: "--"
                val preset = climate?.attrString("preset_mode")?.takeIf { it.isNotBlank() } ?: "—"
                drawEnvRow(canvas, "当前 $cur", "预设 $preset", cy + dm(64f))
            }
        } else {
            val cur = if (offline) "--" else (climate?.attrNumber("current_temperature")?.let { "${fmtTemp(it)}°C" } ?: tempText(states, b))
            val hum = if (offline) "--" else (climate?.attrNumber("current_humidity")?.let { "${fmtNum(it)}%" } ?: humidityText(states, b))
            drawEnvRow(canvas, "室温 $cur", "湿度 $hum", cy + dm(64f))
        }

        val xs = floatArrayOf(cx - dm(167.2f), cx + dm(167.2f), cx - dm(167.2f), cx + dm(167.2f))
        val ys = floatArrayOf(cy - dm(167.2f), cy - dm(167.2f), cy + dm(167.2f), cy + dm(167.2f))
        if (blanket) {
            // 水暖毯：只有 加热/关 + 预设（普通/除螨）
            val presets = climate?.attrList("preset_modes").orEmpty()
            val p0 = presets.getOrNull(0) ?: "普通"
            val p1 = presets.getOrNull(1) ?: "除螨"
            val curPreset = climate?.attrString("preset_mode")
            val on = climate != null && !offline && mode != "off"
            drawNode(
                canvas, "n0", xs[0], ys[0], modeColor("heat"), "加热",
                if (climate == null) "未绑定" else if (offline) "不可用" else if (mode == "heat") "运行中" else "未运行",
                climate != null && !offline && mode == "heat", R.drawable.ic_heat,
                action = { if (climate != null && !offline) setHvacMode("heat") else if (climate == null) listener?.onOpenSettings() },
                collect = collect, out = out
            )
            drawNode(
                canvas, "n1", xs[1], ys[1], 0xFF5CC8FF.toInt(), "电源",
                if (climate == null) "未绑定" else if (offline) "不可用" else if (on) "运行中" else "已关",
                on, R.drawable.ic_power,
                action = { if (climate != null && !offline) togglePower() else if (climate == null) listener?.onOpenSettings() },
                collect = collect, out = out
            )
            drawNode(
                canvas, "n2", xs[2], ys[2], 0xFF9D8CFF.toInt(), p0,
                if (climate == null) "未绑定" else if (offline) "不可用" else if (curPreset == p0) "已选" else "未选",
                climate != null && !offline && curPreset == p0, R.drawable.ic_sleep,
                action = { if (climate != null && !offline) setPreset(p0) else if (climate == null) listener?.onOpenSettings() },
                collect = collect, out = out
            )
            drawNode(
                canvas, "n3", xs[3], ys[3], 0xFF7FE3C4.toInt(), p1,
                if (climate == null) "未绑定" else if (offline) "不可用" else if (curPreset == p1) "已选" else "未选",
                climate != null && !offline && curPreset == p1, R.drawable.ic_dry,
                action = { if (climate != null && !offline) setPreset(p1) else if (climate == null) listener?.onOpenSettings() },
                collect = collect, out = out
            )
        } else {
            val modes = arrayOf(
                "cool" to "制冷",
                "heat" to "制热",
                "dry" to "除湿",
                "fan_only" to "送风"
            )
            val icons = intArrayOf(R.drawable.ic_ac, R.drawable.ic_heat, R.drawable.ic_dry, R.drawable.ic_fan)
            val avail = climate?.attrList("hvac_modes")?.map { it.lowercase() }.orEmpty()
            for (i in 0 until 4) {
                val m = modes[i].first
                val nm = modes[i].second
                val supported = climate == null || avail.isEmpty() || avail.contains(m)
                val active = climate != null && !offline && supported && mode == m
                val status = when {
                    climate == null -> "未绑定"
                    offline -> "不可用"
                    !supported -> "不支持"
                    active -> "运行中"
                    else -> "未运行"
                }
                drawNode(
                    canvas, "n$i", xs[i], ys[i], if (supported) modeColor(m) else C.GRAY, nm, status, active, icons[i],
                    action = {
                        if (climate == null) listener?.onOpenSettings()
                        else if (!offline && supported) setHvacMode(m)
                    },
                    collect = collect, out = out
                )
            }
        }

        val on = climate != null && !offline && mode != "off"
        drawPills(
            canvas,
            listOf(
                Pill("p0", "－", null, false) { if (item != null && !offline) adjustTemp(-climateStep(climate)) },
                Pill("p1", if (on) "关机" else "开机", null, false) { if (item != null && !offline) togglePower() },
                Pill("p2", "＋", null, false) { if (item != null && !offline) adjustTemp(climateStep(climate)) }
            ),
            collect, out
        )
    }

    private fun drawMedia(
        canvas: Canvas,
        states: Map<String, HassState>,
        b: EntityBindings,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        val media = b.mediaPlayer?.let { states[it] }
        val playing = media?.state == "playing"

        drawHubBase(canvas)
        setText(dm(13.6f), C.TEXT2, 0.25f)
        drawCentered(canvas, media?.friendlyName ?: "音箱", cx, cy - dm(66f), dm(250f))

        val song = media?.attrString("media_title")?.takeIf { it.isNotBlank() }
            ?: (if (media == null) "未绑定" else "未在播放")
        setText(dm(34f), C.TEXT, 0.02f, 1)
        drawCentered(canvas, song, cx, cy - dm(18f), dm(250f))

        val artist = media?.attrString("media_artist")?.takeIf { it.isNotBlank() }
        val pos = media?.attrLong("media_position")
        val dur = media?.attrLong("media_duration")
        val meta = listOfNotNull(
            artist,
            if (pos != null && dur != null && dur > 0) "${mmss(pos)} / ${mmss(dur)}" else null
        ).joinToString(" · ")
        setText(dm(15.6f), 0xFF93A3B4.toInt(), 0.04f)
        drawCentered(canvas, meta.ifBlank { "—" }, cx, cy + dm(8f), dm(250f))
        drawDivider(canvas, cy + dm(26f))
        setText(dm(13f), 0xFF7F8F9F.toInt(), 0.04f)
        drawCentered(canvas, mediaStatus(media), cx, cy + dm(50f), dm(250f))

        val xs = floatArrayOf(cx - dm(167.2f), cx + dm(167.2f), cx - dm(167.2f), cx + dm(167.2f))
        val ys = floatArrayOf(cy - dm(167.2f), cy - dm(167.2f), cy + dm(167.2f), cy + dm(167.2f))

        drawNode(
            canvas, "n0", xs[0], ys[0], C.GREEN, "上一首", if (media == null) "未绑定" else "切歌", false, R.drawable.ic_prev,
            action = { if (media != null) repo.callService("media_player", "media_previous_track", media.entityId) else listener?.onOpenSettings() },
            collect = collect, out = out
        )
        drawNode(
            canvas, "n1", xs[1], ys[1], C.GREEN, if (playing) "暂停" else "播放", mediaStatus(media), playing,
            if (playing) R.drawable.ic_pause else R.drawable.ic_play,
            action = { if (media != null) repo.callService("media_player", "media_play_pause", media.entityId) else listener?.onOpenSettings() },
            collect = collect, out = out
        )
        val vol = media?.attrNumber("volume_level")?.let { (it * 100).roundToInt().coerceIn(0, 100) }
        drawNode(
            canvas, "n2", xs[2], ys[2], C.GREEN, "音量", if (vol == null) "未绑定" else "$vol%", false, R.drawable.ic_vol,
            action = { if (media != null) repo.callService("media_player", "volume_down", media.entityId) else listener?.onOpenSettings() },
            collect = collect, out = out
        )
        drawNode(
            canvas, "n3", xs[3], ys[3], C.GREEN, "下一首", if (media == null) "未绑定" else "切歌", false, R.drawable.ic_next,
            action = { if (media != null) repo.callService("media_player", "media_next_track", media.entityId) else listener?.onOpenSettings() },
            collect = collect, out = out
        )
    }

    private fun drawEnv(
        canvas: Canvas,
        states: Map<String, HassState>,
        b: EntityBindings,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        val tempS = b.tempSensor?.let { states[it] }

        drawHubBase(canvas)
        setText(dm(14f), C.TEXT2, 0.3f)
        drawCentered(canvas, "室内环境", cx, cy - dm(58f), dm(220f))

        if (tempS == null) {
            setText(dm(50f), C.TEXT3, 0f, 3)
            drawCentered(canvas, "--", cx, cy + dm(8f), dm(250f))
        } else {
            val raw = tempS.state.toDoubleOrNull()
            val num = if (raw != null) fmtNum(raw) else tempS.state
            val unit = tempS.attrString("unit_of_measurement") ?: "°C"
            setText(dm(85f), C.TEXT, 0f, 3)
            val wNum = textPaint.measureText(num)
            setText(dm(28f), 0xFF9FB0C2.toInt())
            val wUnit = textPaint.measureText(unit)
            val gap = dm(4f)
            val startX = cx - (wNum + gap + wUnit) / 2f
            setText(dm(85f), C.TEXT, 0f, 3)
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(num, startX, cy + dm(12f), textPaint)
            setText(dm(28f), 0xFF9FB0C2.toInt())
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(unit, startX + wNum + gap, cy + dm(12f), textPaint)
            textPaint.textAlign = Paint.Align.CENTER
        }

        drawDivider(canvas, cy + dm(36f))
        val pm = pm25Value(states, b)
        val aq = when {
            pm == null -> "—"
            pm <= 35.0 -> "优"
            pm <= 75.0 -> "良"
            else -> "差"
        }
        val updated = Calendar.getInstance().apply {
            timeInMillis = tempS?.updatedAt ?: System.currentTimeMillis()
        }
        val hm = String.format(Locale.US, "%02d:%02d", updated.get(Calendar.HOUR_OF_DAY), updated.get(Calendar.MINUTE))
        setText(dm(13f), 0xFF7F8F9F.toInt(), 0.04f)
        drawCentered(canvas, "$hm 更新 · 空气 $aq", cx, cy + dm(60f), dm(250f))

        val xs = floatArrayOf(cx - dm(167.2f), cx + dm(167.2f), cx - dm(167.2f), cx + dm(167.2f))
        val ys = floatArrayOf(cy - dm(167.2f), cy - dm(167.2f), cy + dm(167.2f), cy + dm(167.2f))
        val infos = listOf(
            Info("i0", "湿度", humidityText(states, b), 0xFF6CC0FF.toInt()),
            Info("i1", "PM2.5", sensorValue(b.pm25Sensor, states), 0xFF5FD68B.toInt()),
            Info("i2", "CO₂", sensorValue(b.co2Sensor, states), 0xFFFFD27A.toInt()),
            Info("i3", "光照", sensorValue(b.luxSensor, states), 0xFFC9A2FF.toInt())
        )
        for (i in 0 until 4) {
            drawNode(
                canvas, infos[i].key, xs[i], ys[i], infos[i].color, infos[i].label, "", false, null,
                info = true, value = infos[i].value, collect = false, out = out
            )
        }
    }

    // -------------------------------------------------------------- overlays

    private fun drawOverlays(
        canvas: Canvas,
        states: Map<String, HassState>,
        b: EntityBindings,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        val conn = repo.connection.value
        val dotColor = when (conn.kind) {
            ConnKind.CONNECTED -> C.GREEN
            ConnKind.CONNECTING, ConnKind.OFFLINE -> C.ORANGE
            ConnKind.AUTH_FAILED -> C.RED
            ConnKind.NOT_CONFIGURED -> C.GRAY
        }
        val connText = when (conn.kind) {
            ConnKind.CONNECTED -> "已连接"
            ConnKind.CONNECTING -> "连接中"
            ConnKind.OFFLINE -> "重连中"
            ConnKind.AUTH_FAILED -> "令牌无效"
            ConnKind.NOT_CONFIGURED -> "未配置"
        }
        val chipText = when (page) {
            0 -> "${b.roomName.ifBlank { "客厅" }} · $connText"
            1 -> {
                val on = lightsOf(b, states).filterNotNull().count { it.state == "on" }
                "灯光 · $on/4 开"
            }
            2 -> {
                val items = climateItems(b, states)
                val idx = climateIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
                val cur = items.getOrNull(idx)
                val c = cur?.id?.let { states[it] }
                val blanket = cur != null && (c?.let { EntityBindings.isBlanket(it) } ?: cur.blanket)
                val kind = if (blanket) "水暖毯" else "空调"
                val kindOf = { x: ClimateItem -> states[x.id]?.let { EntityBindings.isBlanket(it) } ?: x.blanket }
                val total = items.count { kindOf(it) == blanket }
                val rank = items.take(idx + 1).count { kindOf(it) == blanket }
                val label = if (items.size > 1) "$kind $rank/$total" else kind
                val status = when {
                    cur == null -> "未绑定"
                    c == null || c.state == "unavailable" || c.state == "unknown" -> "离线"
                    c.state == "off" -> "已关"
                    EntityBindings.isBlanket(c) -> "加热 ${targetTempText(c)}"
                    else -> "${modeName(c.state)} ${targetTempText(c)}"
                }
                "$label · $status"
            }
            3 -> "音箱 · ${mediaStatus(b.mediaPlayer?.let { states[it] })}"
            else -> "环境 · 实时"
        }
        drawChip(canvas, dotColor, chipText, collect, out)
        drawArrows(canvas, collect, out)
        drawDots(canvas, collect, out)
        if (collect) {
            out.add(Hit("hub", cx, cy, dm(150f), dm(150f)) {
                if (page == 1) setLightsExpanded(!lightsExpanded)
            })
            if (page == 1 && lightsExpanded) {
                // 点击卡片外任意位置收起
                out.add(Hit("backdrop", cx, cy, dm(640f), dm(640f)) { setLightsExpanded(false) })
            }
        }
    }

    private fun drawChip(
        canvas: Canvas,
        dotColor: Int,
        text: String,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        setText(dm(14.8f), 0xFFB9C6D4.toInt(), 0.06f)
        val tw = textPaint.measureText(text)
        val dot = dm(8.4f)
        val gap = dm(8f)
        val padH = dm(16.8f)
        val h = dm(31f)
        val totalW = padH * 2 + dot + gap + tw
        val chipY = cy - dm(308.8f)
        val rect = RectF(cx - totalW / 2f, chipY - h / 2f, cx + totalW / 2f, chipY + h / 2f)

        fill.shader = null
        fill.style = Paint.Style.FILL
        fill.color = 0x0DFFFFFF
        canvas.drawRoundRect(rect, h / 2f, h / 2f, fill)
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.color = 0x14FFFFFF
        stroke.strokeWidth = dm(1f)
        canvas.drawRoundRect(rect, h / 2f, h / 2f, stroke)
        fill.color = dotColor
        canvas.drawCircle(rect.left + padH + dot / 2f, chipY, dot / 2f, fill)

        setText(dm(14.8f), 0xFFB9C6D4.toInt(), 0.06f)
        textPaint.textAlign = Paint.Align.LEFT
        val fm = textPaint.fontMetrics
        canvas.drawText(text, rect.left + padH + dot + gap, chipY - (fm.ascent + fm.descent) / 2f, textPaint)
        textPaint.textAlign = Paint.Align.CENTER

        if (collect) {
            out.add(Hit("chip", rect.centerX(), chipY, totalW / 2f + dm(4f), h / 2f + dm(6f)) { listener?.onOpenSettings() })
        }
    }

    private fun drawArrows(canvas: Canvas, collect: Boolean, out: MutableList<Hit>) {
        val r = dm(15.2f)
        val k = dm(14.4f) / 24f
        // 箭头与底部页点同处控制环 r=334，让外圈刻度+游标成为独立的一层
        for (i in 0..1) {
            val ax = if (i == 0) cx - dm(334f) else cx + dm(334f)
            fill.shader = null
            fill.style = Paint.Style.FILL
            fill.color = 0x0DFFFFFF
            canvas.drawCircle(ax, cy, r, fill)
            stroke.shader = null
            stroke.style = Paint.Style.STROKE
            stroke.color = 0x14FFFFFF
            stroke.strokeWidth = dm(1.1f)
            canvas.drawCircle(ax, cy, r, stroke)

            path.reset()
            if (i == 0) {
                path.moveTo(ax + (15f - 12f) * k, cy + (5f - 12f) * k)
                path.lineTo(ax + (8f - 12f) * k, cy)
                path.lineTo(ax + (15f - 12f) * k, cy + (19f - 12f) * k)
            } else {
                path.moveTo(ax + (9f - 12f) * k, cy + (5f - 12f) * k)
                path.lineTo(ax + (16f - 12f) * k, cy)
                path.lineTo(ax + (9f - 12f) * k, cy + (19f - 12f) * k)
            }
            stroke.color = 0xFF9FB0C2.toInt()
            stroke.strokeWidth = dm(1.6f)
            canvas.drawPath(path, stroke)

            if (collect) {
                val key = if (i == 0) "prev" else "next"
                out.add(Hit(key, ax, cy, dm(26f), dm(26f)) { setPage(page + if (i == 0) -1 else 1) })
            }
        }
    }

    private fun drawDots(canvas: Canvas, collect: Boolean, out: MutableList<Hit>) {
        val y = cy + dm(334f)
        val h = dm(7.2f)
        val onW = dm(21.6f)
        val gap = dm(8f)
        val widths = FloatArray(PAGES) { i -> if (i == page) onW else h }
        val total = widths.sum() + gap * (PAGES - 1)
        var x = cx - total / 2f
        fill.style = Paint.Style.FILL
        for (i in 0 until PAGES) {
            val w = widths[i]
            val rect = RectF(x, y - h / 2f, x + w, y + h / 2f)
            fill.shader = null
            fill.color = if (i == page) C.ACCENT else 0x38FFFFFF
            canvas.drawRoundRect(rect, h / 2f, h / 2f, fill)
            if (collect) {
                out.add(Hit("dot$i", rect.centerX(), y, w / 2f + dm(5f), dm(15f)) { setPage(i) })
            }
            x += w + gap
        }
    }

    // ------------------------------------------------------------- data glue

    private fun lightsOf(b: EntityBindings, states: Map<String, HassState>): List<HassState?> =
        b.lights.map { id -> id?.let { states[it] } }

    private fun lightPct(s: HassState): Int {
        val b = s.attrNumber("brightness") ?: return 100
        return ((b / 255.0) * 100.0).roundToInt().coerceIn(0, 100)
    }

    private fun lightStatus(s: HassState): String =
        if (s.state == "on") "开 · ${lightPct(s)}%" else "已关"

    private fun modeName(m: String): String = when (m) {
        "cool" -> "制冷"
        "heat" -> "制热"
        "dry" -> "除湿"
        "fan_only" -> "送风"
        "auto", "heat_cool" -> "自动"
        "off" -> "已关"
        else -> m
    }

    private fun modeColor(m: String): Int = when (m) {
        "cool" -> 0xFF5CC8FF.toInt()
        "heat" -> 0xFFFF9D6B.toInt()
        "dry" -> 0xFF7FE3C4.toInt()
        "fan_only" -> 0xFFB7C4D3.toInt()
        else -> C.GRAY
    }

    private fun fmtNum(d: Double): String =
        if (abs(d - d.roundToInt()) < 0.05) d.roundToInt().toString() else String.format(Locale.US, "%.1f", d)

    private fun fmtTemp(d: Double): String = fmtNum(d)

    private fun targetTempText(c: HassState): String =
        c.attrNumber("temperature")?.let { "${fmtTemp(it)}°" } ?: "--"

    private fun sensorRaw(id: String?, states: Map<String, HassState>): String {
        val s = id?.let { states[it] } ?: return "--"
        val raw = s.state
        if (raw.isEmpty() || raw == "unknown" || raw == "unavailable") return "--"
        val num = raw.toDoubleOrNull()
        return if (num != null) fmtNum(num) else raw
    }

    private fun sensorValue(id: String?, states: Map<String, HassState>): String = sensorRaw(id, states)

    private fun sensorWithUnit(id: String?, states: Map<String, HassState>, defaultUnit: String): String {
        val s = id?.let { states[it] } ?: return "--"
        val raw = sensorRaw(id, states)
        if (raw == "--") return "--"
        val unit = s.attrString("unit_of_measurement") ?: defaultUnit
        return when {
            unit.isBlank() -> raw
            unit.startsWith("°") || unit == "%" -> raw + unit
            else -> "$raw $unit"
        }
    }

    private fun tempText(states: Map<String, HassState>, b: EntityBindings): String =
        sensorWithUnit(b.tempSensor, states, "°C")

    private fun humidityText(states: Map<String, HassState>, b: EntityBindings): String =
        sensorWithUnit(b.humiditySensor, states, "%")

    private fun pm25Value(states: Map<String, HassState>, b: EntityBindings): Double? =
        b.pm25Sensor?.let { states[it] }?.state?.toDoubleOrNull()

    private fun mediaStatus(m: HassState?): String = when (m?.state) {
        null -> "未绑定"
        "playing" -> "播放中"
        "paused" -> "已暂停"
        "idle" -> "空闲"
        "off" -> "已关"
        "unavailable" -> "不可用"
        else -> m.state
    }

    private fun mmss(sec: Long): String {
        val s = sec.coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }

    // -------------------------------------------------------------- commands

    private fun toggleLight(s: HassState) {
        repo.callService("light", if (s.state == "on") "turn_off" else "turn_on", s.entityId)
    }

    private fun toggleCover(c: HassState, isOpen: Boolean) {
        repo.callService("cover", if (isOpen) "close_cover" else "open_cover", c.entityId)
    }

    private fun cycleBrightness(st: HassState) {
        val cur = if (st.state == "on") lightPct(st) else 0
        val next = intArrayOf(25, 50, 75, 100).firstOrNull { it > cur } ?: 25
        repo.callService("light", "turn_on", st.entityId, mapOf("brightness_pct" to next))
    }

    private data class ClimateItem(val id: String, val blanket: Boolean)

    /** 温控设备顺序：空调组 → 水暖毯组 → 遗留单槽；按 HA 实体能力判定类型（没拿到状态时用分组兜底）。 */
    private fun climateItems(
        b: EntityBindings = repo.bindings.value,
        states: Map<String, HassState> = repo.states.value
    ): List<ClimateItem> {
        val out = ArrayList<ClimateItem>()
        val seen = HashSet<String>()
        fun add(id: String?, fallbackBlanket: Boolean) {
            val v = id?.trim().orEmpty()
            if (v.isEmpty() || !seen.add(v)) return
            val st = states[v]
            out.add(ClimateItem(v, if (st != null) EntityBindings.isBlanket(st) else fallbackBlanket))
        }
        b.climates.forEach { add(it, false) }
        b.blankets.forEach { add(it, true) }
        add(b.climate, false)
        return out
    }

    private fun currentClimate(): Pair<ClimateItem, HassState?>? {
        val items = climateItems()
        if (items.isEmpty()) return null
        val item = items[climateIndex.coerceIn(0, items.size - 1)]
        return item to repo.states.value[item.id]
    }

    private fun stepClimate(dir: Int) {
        val items = climateItems()
        if (items.size <= 1) return
        val idx = climateIndex.coerceIn(0, items.size - 1)
        climateIndex = floorMod(idx + dir, items.size)
        invalidate()
    }

    private fun climateStep(st: HassState?): Double =
        st?.attrNumber("target_temp_step")?.takeIf { it > 0.0 } ?: 1.0

    private fun setHvacMode(m: String) {
        val pair = currentClimate() ?: return
        val st = pair.second ?: return
        if (st.state == "unavailable" || st.state == "unknown") return
        repo.callService("climate", "set_hvac_mode", pair.first.id, mapOf("hvac_mode" to m))
    }

    private fun setPreset(preset: String) {
        val pair = currentClimate() ?: return
        val st = pair.second ?: return
        if (st.state == "unavailable" || st.state == "unknown") return
        repo.callService("climate", "set_preset_mode", pair.first.id, mapOf("preset_mode" to preset))
    }

    private fun togglePower() {
        val pair = currentClimate() ?: return
        val st = pair.second ?: return
        if (st.state == "unavailable" || st.state == "unknown") return
        repo.callService("climate", if (st.state == "off") "turn_on" else "turn_off", pair.first.id)
    }

    private fun adjustTemp(delta: Double) {
        val pair = currentClimate() ?: return
        val st = pair.second ?: return
        if (st.state == "unavailable" || st.state == "unknown") return
        val cur = st.attrNumber("temperature") ?: return
        val min = st.attrNumber("min_temp") ?: 16.0
        val max = st.attrNumber("max_temp") ?: 32.0
        val step = climateStep(st)
        // 先夹到量程，再按 min 对齐步进（避免 0.1/0.5 档出现 26.300000000000004）
        val raw = (cur + delta).coerceIn(min, max)
        val snapped = (min + Math.round((raw - min) / step) * step).coerceIn(min, max)
        val value = Math.round(snapped * 10.0) / 10.0
        repo.callService("climate", "set_temperature", pair.first.id, mapOf("temperature" to value))
    }

    private fun drawEllipsizedCentered(canvas: Canvas, text: String, baseline: Float, maxW: Float) {
        textPaint.textAlign = Paint.Align.CENTER
        val t = if (textPaint.measureText(text) > maxW) {
            TextUtils.ellipsize(text, textPaint, maxW, TextUtils.TruncateAt.END).toString()
        } else text
        canvas.drawText(t, cx, baseline, textPaint)
    }

    companion object {
        const val PAGES = 5
    }
}
