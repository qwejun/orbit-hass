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
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.orbit.hass.data.DeviceFunctions
import com.orbit.hass.data.DialFunction
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.drawable.DrawableCompat
import com.orbit.hass.R
import com.orbit.hass.data.PageSlide
import com.orbit.hass.data.DialDrag
import com.orbit.hass.data.DialPage
import com.orbit.hass.data.DeviceCatalog
import com.orbit.hass.data.ConnKind
import com.orbit.hass.data.EntityBindings
import com.orbit.hass.data.HassRepository
import com.orbit.hass.data.HassState
import com.orbit.hass.data.StandbyInfo
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Self-drawn 800x800 round control surface: ring, hub, four target nodes and pager pills,
 * with reorderable device dials and a standalone clock.
 */
class DialPagerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Listener {
        fun onDevices(id: String? = null)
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

    private var pages = DialPage.defaults()
    private var pageIndex = 0
    private val page get() = pages[pageIndex].code
    private val pageCount get() = pages.size
    private val startIndex get() = pages.indexOfFirst { it.code != CLOCK }
    private var standby = false

    private fun syncPages(next: List<DialPage>) {
        if (pages === next || pages == next) return
        dismissPicker()
        resetTouch()
        val old = animator
        animator = null
        old?.cancel()
        collapseLightsImmediate()
        pages = next
        pageIndex = startIndex
        offset = pageIndex.toFloat()
        hits = emptyList()
        glows.clear()
    }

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
    private var downInCircle = false
    private var drag: DialDrag? = null
    private var downHit: Hit? = null
    private var pressTime = 0L
    private var pressedId: String? = null
    private var pressedState: String? = null
    private var longPressAction: (() -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private val longPressRunnable = Runnable {
        val a = longPressAction?.takeIf { sameTarget() && hits.any { it.key == pressedKey } }
        resetTouch()
        if (a != null) {
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            a()
        }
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
        // Keep the dial on the window canvas without a cached hardware layer.
        setLayerType(LAYER_TYPE_NONE, null)
        isClickable = true
    }

    fun attach(repository: HassRepository, l: Listener) {
        repo = repository
        listener = l
        syncPages(repo.bindings.value.pages)
        invalidate()
    }

    fun setPage(target: Int, animate: Boolean = true) {
        val t = floorMod(target, pageCount)
        if (t == pageIndex && animator?.isRunning != true && offset == pageIndex.toFloat()) return
        if (t != pageIndex) collapseLightsImmediate()
        val from = offset
        var to = t.toFloat()
        val diff = to - from
        if (diff > pageCount / 2f) to -= pageCount
        if (diff < -pageCount / 2f) to += pageCount
        if (pageCount == 2 && abs(diff) == 1f && target != t) to = target.toFloat()
        pageIndex = t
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
        anim.duration = (115 + 145 * min(1f, abs(to - from))).toLong()
        anim.interpolator = DecelerateInterpolator()
        anim.addUpdateListener {
            if (animator !== it) return@addUpdateListener
            offset = it.animatedValue as Float
            invalidate()
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (animator === animation) {
                    offset = pageIndex.toFloat()
                    animator = null
                    invalidate()
                }
            }
        })
        animator = anim
        anim.start()
    }

    val inStandby: Boolean get() = standby || page == CLOCK

    fun enterStandby() {
        dismissPicker()
        resetTouch()
        collapseLightsImmediate()
        setPage(startIndex, false)
        standby = true
        hits = emptyList()
        invalidate()
    }

    fun handleBack(): Boolean {
        if (picker != null) { dismissPicker(); return true }
        if (lightsExpanded) {
            setLightsExpanded(false)
            return true
        }
        if (standby || pageIndex != startIndex) {
            standby = false
            setPage(startIndex, false)
            invalidate()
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

    private fun deviceFor(key: String?): String? {
        if (key == null) return null
        val b = repo.bindings.value
        if (page == 6 && key.startsWith("fn:")) {
            val spec = pages[pageIndex]
            if (pages != b.pages) return null
            val selected = key.substringAfter(':').substringAfter(':')
            return functions(spec).firstOrNull { it.key == selected && it.type in listOf("power","brightness") }?.entity
        }
        if (page == 0 && key.startsWith("home:")) {
            val slot = key.substringAfter(':').substringBefore(':').toIntOrNull() ?: return null
            return pages[pageIndex].bindings(b).homeIds().getOrNull(slot)
        }
        if (page == 1 && (key.startsWith("n") || key.startsWith("r"))) {
            val slot = key.drop(1).toIntOrNull() ?: return null
            return b.lights.getOrNull(slot)
        }
        return null
    }

    private fun sameTarget() = deviceFor(pressedKey) == pressedId &&
        (pressedId == null || pressedState == repo.states.value[pressedId]?.state)

    private fun resetTouch() {
        endPress()
        drag = null
        downHit = null
        pressedId = null
        pressedState = null
        invalidate()
    }

    override fun onDetachedFromWindow() {
        dismissPicker()
        val old = animator
        animator = null
        old?.cancel()
        collapseLightsImmediate()
        offset = pageIndex.toFloat()
        resetTouch()
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!::repo.isInitialized) return false
        if (standby) {
            // Consume the whole wake gesture so a device beneath it never receives the tap.
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                resetTouch()
                standby = false
                invalidate()
            }
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetTouch()
                downX = event.x
                downY = event.y
                downInCircle = hypot(event.x - cx, event.y - cy) <= dm(165f)
                val hit = hits.filter { it.contains(event.x, event.y, 1.08f) }
                    .minByOrNull { if (it.key == "hub" || it.key == "backdrop") Float.MAX_VALUE else hypot(event.x - it.centerX, event.y - it.centerY) }
                downHit = hit
                pressedKey = hit?.key
                pressedId = deviceFor(pressedKey)
                val st = repo.states.value[pressedId]
                pressedState = st?.state
                pressTime = event.eventTime
                drag = DialDrag(st?.takeIf { repo.connection.value.kind == ConnKind.CONNECTED && !lightsExpanded })
                if (hit != null) {
                    longPressAction = longPressFor(hit)
                    if (longPressAction != null) handler.postDelayed(longPressRunnable, HOLD_MS)
                }
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val motion = drag ?: return true
                val dx = (event.x - downX) / u
                val dy = (event.y - downY) / u
                motion.move(dx, dy)
                if (motion.mode != DialDrag.Mode.PRESS) {
                    handler.removeCallbacks(longPressRunnable)
                    longPressAction = null
                    pressedKey = null
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    when (motion.mode) {
                        DialDrag.Mode.PRESS -> {
                            val hit = hits.firstOrNull { it.key == pressedKey }
                            if (hit != null && sameTarget() && hit.contains(event.x, event.y, 1.25f)) hit.action()
                        }
                        DialDrag.Mode.PAGE -> {
                            if (abs(dx) > 34f && abs(dx) > abs(dy)) {
                                val step = if (dx < 0) 1 else -1
                                if (page == 2 && downInCircle && climateItems().size > 1) stepClimate(step)
                                else setPage(pageIndex + step)
                            } else if (animator == null && offset != pageIndex.toFloat()) setPage(pageIndex)
                        }
                        DialDrag.Mode.DIM -> {
                            val id = deviceFor(downHit?.key)
                            val pct = motion.brightness(repo.states.value[id], repo.connection.value.kind == ConnKind.CONNECTED)
                            if (id != null && id == pressedId && pct != null)
                                repo.callService("light", "turn_on", id, mapOf("brightness_pct" to pct))
                        }
                        DialDrag.Mode.CANCEL -> Unit
                    }
                    resetTouch()
                } else if (motion.mode == DialDrag.Mode.PAGE && animator == null && !lightsExpanded &&
                    !(page == 2 && downInCircle && climateItems().size > 1)) {
                    if (pageCount > 1) offset = pageIndex + motion.travel
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                if (animator == null && offset != pageIndex.toFloat()) setPage(pageIndex)
                resetTouch()
            }
        }
        invalidate()
        return true
    }

    private fun endPress() {
        handler.removeCallbacks(longPressRunnable)
        pressedKey = null
        longPressAction = null
    }

    private fun longPressFor(hit: Hit): (() -> Unit)? {
        if (hit.key == "hub" || hit.key == "chip") return { listener?.onOpenSettings() }
        if (page == 6 && hit.key.startsWith("fn:")) {
            val spec = pages[pageIndex]
            val slot = hit.key.substringAfter(':').substringBefore(':').toInt()
            return { if (pages[pageIndex] == spec && pages == repo.bindings.value.pages) changeFunction(spec, slot) }
        }
        if (hit.key.startsWith("home:")) {
            val id = deviceFor(hit.key) ?: return null
            return { if (deviceFor(hit.key) == id) listener?.onDevices(id) }
        }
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
        syncPages(b.pages)
        if (standby) {
            drawClock(canvas, states, b)
            return
        }
        val animating = animator != null || lightsAnim != null
        val collecting = !animating && offset == pageIndex.toFloat()
        val newHits = ArrayList<Hit>()

        val lo = PageSlide.first(offset)
        val seam = PageSlide.seam(offset, width)
        // No crossfade or offscreen layer. Each pixel belongs to only one page.
        for (p in lo..lo + 1) {
            val left = if (p == lo) 0 else seam
            val right = if (p == lo) seam else width
            if (right <= left) continue
            canvas.save()
            canvas.clipRect(left, 0, right, height)
            canvas.translate((if (p == lo) seam - width else seam).toFloat(), 0f)
            drawPage(canvas, floorMod(p, pageCount), states, b, collecting && p == pageIndex, newHits)
            canvas.restore()
        }

        // Hide the stationary chip and arrows while the moving controls cross their positions.
        if (animator == null && offset == pageIndex.toFloat()) {
            drawOverlays(canvas, states, b, true, newHits)
        } else if (pageCount > 1 && page != CLOCK) {
            drawDots(canvas, animating, newHits)
        }
        hits = newHits
        drawTouchFeedback(canvas)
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
        val travel = drag?.takeIf { it.mode == DialDrag.Mode.PAGE }?.travel ?: 0f
        val cursor = if (travel > 0) 15f - travel * 16f else 45f - travel * 16f
        for (i in 0 until 60) {
            val deg = i * 6f - 90f
            // 12/3/6/9 四个整点刻度加长加亮，与 5 分钟刻度形成层次
            val quarter = i % 15 == 0
            val major = i % 5 == 0
            val a = Math.toRadians(deg.toDouble())
            val r1 = dm(when { quarter -> 350f; major -> 358f; else -> 370f })
            val r2 = dm(380f)
            val c = cos(a).toFloat()
            val s = sin(a).toFloat()
            stroke.strokeWidth = dm(when { quarter -> 2.8f; major -> 2f; else -> 1f })
            stroke.color = when {
                quarter -> 0x52FFFFFF.toInt()
                major -> 0x29FFFFFF
                else -> 0x12FFFFFF
            }
            if (travel != 0f && abs(i - cursor) < 4f) {
                stroke.color = argb((1f - abs(i - cursor) / 4f) * min(1f, abs(travel) * 7f), C.ACCENT2)
                stroke.strokeWidth = dm(3f)
            }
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
        val spec = pages[p]
        nodeOrder = spec.order
        when (spec.code) {
            6 -> drawDevice(canvas, states, b, spec, collect, out)
            0 -> drawOverview(canvas, states, spec.bindings(b), collect, out)
            1 -> drawLights(canvas, states, b, collect, out)
            2 -> drawClimate(canvas, states, b, collect, out)
            3 -> drawMedia(canvas, states, b, collect, out)
            CLOCK -> {
                drawClock(canvas, states, b)
                if (collect) out.add(Hit("clock", cx, cy, dm(407f), dm(407f)) { setPage(startIndex, false) })
            }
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

    private var nodeOrder = listOf(0,1,2,3)

    private fun drawNode(
        canvas: Canvas,
        key: String,
        originalX: Float,
        originalY: Float,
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
        val logical = (if (originalY < cy) 0 else 2) + (if (originalX < cx) 0 else 1)
        val physical = nodeOrder.indexOf(logical)
        val centerX = cx + if (physical % 2 == 0) -abs(originalX-cx) else abs(originalX-cx)
        val centerY = cy + if (physical < 2) -abs(originalY-cy) else abs(originalY-cy)
        val lit = active && iconRes == R.drawable.ic_light
        val strength = if (iconRes == R.drawable.ic_light) glow(key, active) else if (active) 1f else 0f
        val radius = dm(69.6f)
        val rr = if (pressedKey == key) radius * 0.955f else radius
        fill.style = Paint.Style.FILL
        if (strength > 0f) {
            fill.shader = RadialGradient(
                centerX, centerY, rr * 1.72f,
                intArrayOf(argb(0.30f * strength, color), argb(0.08f * strength, color), 0x00000000),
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
            if (iconRes == R.drawable.ic_light) {
                fill.shader = RadialGradient(
                    centerX, centerY - rr * 0.38f, rr * 1.45f,
                    intArrayOf(argb(strength, 0x86561B), argb(strength, 0x503615), argb(strength, 0x261F19)),
                    floatArrayOf(0f, 0.64f, 1f), Shader.TileMode.CLAMP
                )
            }
            canvas.drawCircle(centerX, centerY, rr, fill)
        } else {
            fill.shader = null
            fill.color = 0x0BFFFFFF
            canvas.drawCircle(centerX, centerY, rr, fill)
        }
        fill.shader = null
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.color = if (active) argb(0.85f, color) else 0x14FFFFFF
        stroke.strokeWidth = dm(1.2f)
        canvas.drawCircle(centerX, centerY, rr, stroke)

        if (info) {
            setText(dm(14.4f), 0xFF8D9CAB.toInt(), 0.04f)
            drawCentered(canvas, label, centerX, centerY - dm(10f), rr * 1.5f)
            setText(dm(24f), color)
            drawCentered(canvas, value, centerX, centerY + dm(24f), rr * 1.5f)
        } else {
            if (iconRes != null) {
                val d = icon(if (lit) R.drawable.ic_light_on else iconRes)
                if (d != null) {
                    DrawableCompat.setTint(d, if (lit) 0xFFFFDF7A.toInt() else if (active) color else C.LABEL)
                    val isz = dm(36f).roundToInt()
                    val top = (centerY - dm(25f) - isz / 2f).roundToInt()
                    d.setBounds((centerX - isz / 2f).roundToInt(), top, (centerX + isz / 2f).roundToInt(), top + isz)
                    d.draw(canvas)
                }
            }
            setText(dm(17f), if (active) C.TEXT else C.LABEL, 0.02f, 1)
            drawCentered(canvas, label, centerX, centerY + dm(18f), rr * 1.61f)
            setText(dm(14.5f), if (lit) 0xFFFFE18C.toInt() else if (active) color else C.LABEL, 0f, 1)
            drawCentered(canvas, status, centerX, centerY + dm(41f), rr * 1.48f)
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

    private fun drawClock(canvas: Canvas, states: Map<String, HassState>, b: EntityBindings) {
        val cal = Calendar.getInstance()
        val sec = cal.get(Calendar.SECOND)
        val headDeg = sec * 6f - 90f
        val ringR = dm(338f)
        stroke.style = Paint.Style.STROKE
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.shader = null
        stroke.strokeWidth = dm(2f)
        stroke.color = 0x1F8BBBE4
        canvas.drawCircle(cx, cy, ringR, stroke)

        // 流星拖尾：沿圆弧由尾到头铺一串渐细渐淡的圆点。
        // 不用 SweepGradient——本机硬件加速画布上该着色器不生效，整段尾巴会直接消失。
        // 每 0.5° 一个点（间距约 3px，小于中段直径），相邻圆点重叠后连成平滑光带。
        val tailDeg = 82f
        val dots = 164
        fill.style = Paint.Style.FILL
        fill.shader = null
        for (i in dots downTo 0) {                      // 由尾到头绘制，头部点压在最上层
            val t = i / dots.toFloat()                  // 0 = 头部，1 = 尾端
            val a = Math.toRadians((headDeg - tailDeg * t).toDouble())
            val k = 1f - t
            fill.color = argb(k * k, C.ACCENT2)
            canvas.drawCircle(cx + ringR * cos(a).toFloat(), cy + ringR * sin(a).toFloat(),
                dm(0.8f + 2f * k), fill)
        }
        // 头部光点：由外到内两层柔光 + 高光芯
        val angle = Math.toRadians(headDeg.toDouble())
        val px = cx + ringR * cos(angle).toFloat()
        val py = cy + ringR * sin(angle).toFloat()
        fill.shader = RadialGradient(px, py, dm(40f), 0x2E5EDBFF, 0x005EDBFF, Shader.TileMode.CLAMP)
        canvas.drawCircle(px, py, dm(40f), fill)
        fill.shader = RadialGradient(px, py, dm(24f), 0xAA5EDBFF.toInt(), 0x005EDBFF, Shader.TileMode.CLAMP)
        canvas.drawCircle(px, py, dm(24f), fill)
        fill.shader = null
        fill.color = 0xFFD1FAFF.toInt()
        canvas.drawCircle(px, py, dm(6.2f), fill)
        fill.color = 0xFFFFFFFF.toInt()
        canvas.drawCircle(px, py, dm(3f), fill)

        // 纵向分三组，组内紧（约 22px）、组间松（约 82px），避免五行等距堆成一坨：
        // 上组 天气主行(-206) + 副信息(-144)；中组 时间 156 号(基线 +50)；下组 日期(+154) + 室内(+196)
        setText(dm(156f), C.TEXT, 0.01f, 3)
        drawCentered(canvas, String.format(Locale.US, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE)), cx, cy + dm(50f), dm(565f))
        val day = C.WEEK[cal.get(Calendar.DAY_OF_WEEK) - 1]
        setText(dm(24f), C.LABEL, 0.08f)
        drawCentered(canvas, "${cal.get(Calendar.MONTH) + 1}月${cal.get(Calendar.DAY_OF_MONTH)}日 · $day",
            cx, cy + dm(154f), dm(456f))

        // 天气主行：图标 + 温度状况 + 今日高低温（实体不带高低温属性时只显示主行）
        val weather = StandbyInfo.weather(states, b)
        if (weather != null) {
            val midY = cy - dm(206f)
            val iconR = dm(24f)
            val gap = dm(11f)
            val gap2 = dm(13f)
            val mainColor = 0xFFEAF2FA.toInt()
            setText(dm(34f), mainColor, 0.02f)
            val mainW = textPaint.measureText(weather.text)
            val hl = weather.highLow
            var hlW = 0f
            if (hl != null) {
                setText(dm(24f), C.LABEL, 0.02f)
                hlW = textPaint.measureText(hl)
            }
            val total = iconR * 2 + gap + mainW + (if (hl != null) gap2 + hlW else 0f)
            val left = cx - total / 2f
            drawWeatherIcon(canvas, weather.code, left + iconR, midY, iconR)
            setText(dm(34f), mainColor, 0.02f)
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(weather.text, left + iconR * 2 + gap, midY + dm(12f), textPaint)
            if (hl != null) {
                setText(dm(24f), C.LABEL, 0.02f)
                textPaint.textAlign = Paint.Align.LEFT
                canvas.drawText(hl, left + iconR * 2 + gap + mainW + gap2, midY + dm(8.5f), textPaint)
            }
        }
        // 天气副信息：每 5 秒轮换一项；只读实体属性，不产生请求
        if (weather != null && weather.details.isNotEmpty()) {
            val detail = weather.details[(sec / 5) % weather.details.size]
            setText(dm(20f), C.TEXT2, 0.06f)
            drawCentered(canvas, detail, cx, cy - dm(144f), dm(330f))
        }
        // 室内温湿度行：日期下方，没有可用传感器数值时隐藏。
        val indoor = StandbyInfo.indoor(states, b)
        if (indoor != null) {
            setText(dm(24f), C.TEXT2, 0.04f)
            drawCentered(canvas, indoor, cx, cy + dm(196f), dm(460f))
        }
    }

    private fun drawWeatherIcon(canvas: Canvas, code: String, x: Float, y: Float, r: Float) {
        fill.shader = null
        fill.style = Paint.Style.FILL
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        val sunC = 0xFFFFD58A.toInt()
        val cloudC = 0xFFBBC9D8.toInt()
        val rainC = 0xFF7CE7FF.toInt()
        val snowC = 0xFFEAF4FF.toInt()

        fun sunShape(sx: Float, sy: Float, sr: Float) {
            fill.style = Paint.Style.FILL
            fill.color = sunC
            canvas.drawCircle(sx, sy, sr, fill)
            stroke.style = Paint.Style.STROKE
            stroke.strokeWidth = sr * 0.28f
            stroke.strokeCap = Paint.Cap.ROUND
            stroke.color = sunC
            for (i in 0 until 8) {
                val a = Math.toRadians((i * 45).toDouble())
                val ux = cos(a).toFloat()
                val uy = sin(a).toFloat()
                canvas.drawLine(
                    sx + ux * sr * 1.42f, sy + uy * sr * 1.42f,
                    sx + ux * sr * 1.92f, sy + uy * sr * 1.92f, stroke
                )
            }
        }

        fun cloudShape(ccx: Float, ccy: Float, w: Float) {
            fill.style = Paint.Style.FILL
            fill.color = cloudC
            canvas.drawCircle(ccx - w * 0.30f, ccy + w * 0.06f, w * 0.30f, fill)
            canvas.drawCircle(ccx + w * 0.02f, ccy - w * 0.12f, w * 0.40f, fill)
            canvas.drawCircle(ccx + w * 0.34f, ccy + w * 0.06f, w * 0.28f, fill)
            canvas.drawRoundRect(
                RectF(ccx - w * 0.56f, ccy + w * 0.04f, ccx + w * 0.58f, ccy + w * 0.32f),
                w * 0.14f, w * 0.14f, fill
            )
        }

        fun drops(count: Int, color: Int, round: Boolean, top: Float, bottom: Float) {
            if (round) {
                fill.style = Paint.Style.FILL
                fill.color = color
                for (i in 0 until count) {
                    val dx = (i - (count - 1) / 2f) * r * 0.42f
                    canvas.drawCircle(x + dx, y + top + r * 0.1f, r * 0.11f, fill)
                }
            } else {
                stroke.style = Paint.Style.STROKE
                stroke.strokeCap = Paint.Cap.ROUND
                stroke.strokeWidth = r * 0.14f
                stroke.color = color
                for (i in 0 until count) {
                    val dx = (i - (count - 1) / 2f) * r * 0.42f
                    canvas.drawLine(x + dx + r * 0.08f, y + top, x + dx - r * 0.06f, y + bottom, stroke)
                }
            }
        }

        when (code.lowercase(Locale.US)) {
            "sunny" -> sunShape(x, y, r * 0.50f)
            "clear-night" -> {
                val big = Path().apply { addCircle(x, y, r * 0.62f, Path.Direction.CW) }
                val cut = Path().apply { addCircle(x + r * 0.30f, y - r * 0.22f, r * 0.52f, Path.Direction.CW) }
                val moon = Path().apply { op(big, cut, Path.Op.DIFFERENCE) }
                fill.style = Paint.Style.FILL
                fill.color = sunC
                canvas.drawPath(moon, fill)
            }
            "partlycloudy" -> {
                sunShape(x - r * 0.34f, y - r * 0.30f, r * 0.34f)
                cloudShape(x + r * 0.14f, y + r * 0.18f, r * 1.22f)
            }
            "rainy", "pouring" -> {
                cloudShape(x, y - r * 0.22f, r * 1.5f)
                drops(if (code.equals("pouring", true)) 4 else 3, rainC, false, r * 0.34f, r * 0.80f)
            }
            "snowy", "snowy-rainy" -> {
                cloudShape(x, y - r * 0.22f, r * 1.5f)
                drops(3, snowC, true, r * 0.46f, r * 0.8f)
            }
            "lightning", "lightning-rainy" -> {
                cloudShape(x, y - r * 0.30f, r * 1.5f)
                val bolt = Path().apply {
                    moveTo(x + r * 0.10f, y + r * 0.10f)
                    lineTo(x - r * 0.24f, y + r * 0.56f)
                    lineTo(x + r * 0.02f, y + r * 0.56f)
                    lineTo(x - r * 0.12f, y + r * 0.94f)
                    lineTo(x + r * 0.30f, y + r * 0.42f)
                    lineTo(x + r * 0.04f, y + r * 0.42f)
                    close()
                }
                fill.style = Paint.Style.FILL
                fill.color = sunC
                canvas.drawPath(bolt, fill)
            }
            "fog" -> {
                stroke.style = Paint.Style.STROKE
                stroke.strokeCap = Paint.Cap.ROUND
                stroke.strokeWidth = r * 0.16f
                stroke.color = cloudC
                // 三长一短错开排布
                canvas.drawLine(x - r * 0.78f, y - r * 0.40f, x + r * 0.78f, y - r * 0.40f, stroke)
                canvas.drawLine(x - r * 0.52f, y, x + r * 0.90f, y, stroke)
                canvas.drawLine(x - r * 0.90f, y + r * 0.40f, x + r * 0.78f, y + r * 0.40f, stroke)
                canvas.drawLine(x - r * 0.30f, y + r * 0.74f, x + r * 0.44f, y + r * 0.74f, stroke)
            }
            "hail" -> {
                cloudShape(x, y - r * 0.24f, r * 1.5f)
                drops(3, snowC, true, r * 0.46f, r * 0.8f)
            }
            "windy", "windy-variant" -> {
                stroke.style = Paint.Style.STROKE
                stroke.strokeCap = Paint.Cap.ROUND
                stroke.strokeWidth = r * 0.16f
                stroke.color = cloudC
                canvas.drawLine(x - r * 0.85f, y - r * 0.36f, x + r * 0.55f, y - r * 0.36f, stroke)
                canvas.drawLine(x - r * 0.70f, y + r * 0.04f, x + r * 0.85f, y + r * 0.04f, stroke)
                canvas.drawLine(x - r * 0.30f, y + r * 0.44f, x + r * 0.62f, y + r * 0.44f, stroke)
                val curl = RectF(x + r * 0.35f, y - r * 0.62f, x + r * 0.85f, y - r * 0.12f)
                canvas.drawArc(curl, -100f, 230f, false, stroke)
            }
            else -> cloudShape(x, y, r * 1.5f)
        }
    }

    private fun drawTouchFeedback(canvas: Canvas) {
        val motion = drag ?: return
        val hit = downHit ?: return
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeCap = Paint.Cap.ROUND
        if (motion.mode == DialDrag.Mode.DIM) {
            val id = deviceFor(hit.key)
            val valid = id == pressedId && repo.connection.value.kind == ConnKind.CONNECTED &&
                repo.states.value[id]?.state == "on"
            val r = dm(144f)
            fill.shader = null
            fill.color = 0xFF131B25.toInt()
            canvas.drawCircle(cx, cy, r, fill)
            stroke.color = 0x33FFCD73
            stroke.strokeWidth = dm(7f)
            canvas.drawArc(cx-r, cy-r, cx+r, cy+r, 135f, 270f, false, stroke)
            if (valid) {
                stroke.color = 0xFFFFD276.toInt()
                canvas.drawArc(cx-r, cy-r, cx+r, cy+r, 135f, motion.percent * 2.7f, false, stroke)
            }
            setText(dm(19f), C.LABEL)
            drawCentered(canvas, "亮度预览", cx, cy - dm(56f), dm(185f))
            setText(dm(58f), 0xFFFFDC94.toInt(), 0f, 1)
            drawCentered(canvas, if (valid) "${motion.percent}%" else "—", cx, cy + dm(19f), dm(230f))
            setText(dm(17f), C.LABEL)
            drawCentered(canvas, if (valid) "松开应用 · 横移取消" else "已取消", cx, cy + dm(72f), dm(202f))
        } else if (motion.mode == DialDrag.Mode.PRESS && pressedKey != null) {
            val elapsed = (SystemClock.uptimeMillis() - pressTime).coerceAtLeast(0)
            val hold = longPressAction != null
            val progress = (elapsed.toFloat() / HOLD_MS).coerceIn(0f, 1f)
            val r = min(hit.rx, hit.ry)
            if (r < dm(40f) || hit.key == "backdrop" || hit.key == "clock") return
            val x = hit.centerX
            val y = hit.centerY
            stroke.strokeWidth = dm(3.5f)
            stroke.color = if (pressedState == "on") 0xFFFFDB82.toInt() else C.ACCENT2
            canvas.drawArc(x-r, y-r, x+r, y+r, -90f, if (hold) 360f * progress else 360f, false, stroke)
            if (hold && progress < 1f) postInvalidateOnAnimation()
        }
    }

    private data class Glow(val id: String, val on: Boolean, val since: Long)
    private val glows = mutableMapOf<String, Glow>()

    // Only HA-confirmed state changes trigger the light-up animation.
    private fun glow(key: String, active: Boolean): Float {
        if (animator != null || drag?.mode == DialDrag.Mode.PAGE) return if (active) 1f else 0f
        val id = deviceFor(key) ?: return if (active) 1f else 0f
        val now = SystemClock.uptimeMillis()
        val slot = if (key.startsWith("home:")) key.substringBeforeLast(':').substringBeforeLast(':') else key
        val last = glows[slot]
        if (last == null || last.id != id || last.on != active) {
            val animate = last?.id == id && repo.connection.value.kind == ConnKind.CONNECTED
            glows[slot] = Glow(id, active, if (animate) now else now - 240)
        }
        val t = ((now - glows.getValue(slot).since) / 240f).coerceIn(0f, 1f)
        if (t < 1f) postInvalidateOnAnimation()
        val eased = t * t * (3f - 2f * t)
        return if (active) eased else 1f - eased
    }

    var onPickerChanged: (() -> Unit)? = null
    val choosingFunction get() = picker != null

    fun cancelForVoice() {
        if (drag?.mode == DialDrag.Mode.PAGE && animator == null) setPage(pageIndex, false)
        resetTouch()
    }

    private var picker: View? = null

    private fun dismissPicker() {
        picker?.let { (it.parent as? ViewGroup)?.removeView(it) }
        val visible = picker != null
        picker = null
        if (visible) onPickerChanged?.invoke()
    }

    private fun pick(title: String, items: List<String>, select: (Int) -> Unit) {
        val root = parent as? ViewGroup ?: return
        dismissPicker()
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(C.BG_EDGE)
            isClickable = true
        }
        fun row(label: String, color: Int) = TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dm(27f))
            setTextColor(color)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            minHeight = dm(83f).roundToInt()
        }
        val width = dm(486f).roundToInt()
        panel.addView(row(title, C.ACCENT2), width, -2)
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        items.forEachIndexed { i, label ->
            list.addView(row(label, C.TEXT).apply {
                setBackgroundResource(android.R.drawable.list_selector_background)
                setOnClickListener {
                    if (picker === panel) {
                        dismissPicker()
                        select(i)
                    }
                }
            }, -1, -2)
        }
        panel.addView(ScrollView(context).apply { addView(list) }, width, dm(420f).roundToInt())
        panel.addView(row("返回", C.ACCENT).apply { setOnClickListener { dismissPicker() } }, width, -2)
        picker = panel
        onPickerChanged?.invoke()
        root.addView(panel, -1, -1)
    }

    private fun functions(spec: DialPage) = DeviceFunctions.all(spec.entity, repo.states.value, repo.groups)

    private fun changeFunction(spec: DialPage, i: Int) {
        val choices = functions(spec)
        val labels = choices.map { (if (it.key == spec.slots[i]) "✓  " else "") + it.label }
        pick("更换功能", labels + "留空") { index ->
            val b = repo.bindings.value
            if (pages != b.pages || pages[pageIndex] != spec) return@pick
            val key = choices.getOrNull(index)?.key
            if (key != null && functions(spec).none { it.key == key }) {
                listener?.onToast("设备已变化，请重新选择")
                return@pick
            }
            val updated = spec.withSlot(i, key)
            if (updated == spec) return@pick
            pages = pages.toMutableList().also { it[pageIndex] = updated }
            hits = emptyList()
            repo.updateBindings(b.copy(pages = pages))
            invalidate()
            listener?.onToast("已保存")
        }
    }

    private fun useFunction(spec: DialPage, i: Int, fn: DialFunction?) {
        if (pages != repo.bindings.value.pages || pages[pageIndex] != spec) return
        if (fn == null) {
            changeFunction(spec, i)
            return
        }
        if (fn.choices.isEmpty() || repo.connection.value.kind != ConnKind.CONNECTED) {
            listener?.onToast(if (repo.connection.value.kind == ConnKind.CONNECTED) fn.status.ifBlank { "暂无操作" } else "未连接")
            return
        }
        fun send(a: DeviceCatalog.Action) {
            val live = functions(spec).firstOrNull { it.key == fn.key }
            if (repo.connection.value.kind != ConnKind.CONNECTED || pages != repo.bindings.value.pages ||
                pages[pageIndex] != spec || live == null || a !in live.choices) {
                listener?.onToast("状态已变化，请重试")
                return
            }
            repo.callService(fn.entity.substringBefore('.'), a.service, fn.entity, a.data)
        }
        if (fn.choices.size == 1 && fn.type !in listOf("mode","temperature","fan","swing","preset","select"))
            send(fn.choices.single())
        else pick(fn.label, fn.choices.map { it.label }) { send(fn.choices[it]) }
    }

    private fun drawDevice(canvas: Canvas, states: Map<String,HassState>, b: EntityBindings,
                           spec: DialPage, collect: Boolean, out: MutableList<Hit>) {
        val st = states[spec.entity]
        val online = repo.connection.value.kind == ConnKind.CONNECTED
        drawHubBase(canvas)
        setText(dm(37f), C.TEXT, 0.02f, 1)
        drawCentered(canvas, spec.title.ifBlank { b.name(spec.entity, st) }, cx, cy - dm(3f), dm(245f))
        setText(dm(22f), if (online && DeviceCatalog.active(st)) C.ACCENT2 else C.TEXT2)
        val status = if (st?.domain == "climate") modeName(st.state) else DeviceCatalog.status(st)
        drawCentered(canvas, if (online) status else "未连接", cx, cy + dm(44f), dm(205f))
        val options = DeviceFunctions.all(spec.entity, states, repo.groups).associateBy { it.key }
        spec.slots.forEachIndexed { i, key ->
            val fn = options[key]
            val light = fn?.entity?.startsWith("light.") == true
            val glyph = when (fn?.type) {
                null -> null
                "fan", "speed", "swing", "oscillate" -> R.drawable.ic_fan
                "temperature" -> R.drawable.ic_heat
                "mode" -> R.drawable.ic_ac
                "media_play" -> R.drawable.ic_play
                "media_pause" -> R.drawable.ic_pause
                "media_next_track" -> R.drawable.ic_next
                "media_previous_track" -> R.drawable.ic_prev
                "volume_up", "volume_down" -> R.drawable.ic_vol
                "preset" -> R.drawable.ic_sleep
                "power" -> if (light) R.drawable.ic_light else R.drawable.ic_power
                else -> if (light) R.drawable.ic_light else if (fn.entity.startsWith("cover.")) R.drawable.ic_curtain else R.drawable.ic_home
            }
            val text = when {
                fn == null -> "长按选择"
                !online -> "未连接"
                else -> fn.status
            }
            drawNode(canvas, "fn:$i:$key", cx + dm(if (i%2 == 0) -167.2f else 167.2f),
                cy + dm(if (i < 2) -167.2f else 167.2f), if (light) C.ORANGE else C.ACCENT,
                fn?.label ?: if (key == null) "＋" else "不可用", text, online && fn?.active == true, glyph,
                action = { useFunction(spec, i, fn) }, collect = collect, out = out)
        }
    }

    private fun drawOverview(
        canvas: Canvas,
        states: Map<String, HassState>,
        b: EntityBindings,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        drawHubBase(canvas)

        setText(dm(40f), C.TEXT, 0.04f, 1)
        drawCentered(canvas, b.roomName.ifBlank { "客厅" }, cx, cy - dm(2f), dm(239f))
        setText(dm(19f), 0xFFB3CFEB.toInt(), 0.07f)
        drawCentered(canvas, "设备库  ›", cx, cy + dm(44f), dm(194f))

        val xL = cx - dm(167.2f)
        val xR = cx + dm(167.2f)
        val yT = cy - dm(167.2f)
        val yB = cy + dm(167.2f)

        val online = repo.connection.value.kind == ConnKind.CONNECTED
        b.homeIds().forEachIndexed { i, id ->
            val st = states[id]
            val domain = id?.substringBefore('.')
            val active = online && DeviceCatalog.active(st)
            val service = if (online) DeviceCatalog.quickService(st) else null
            val key = "home:$i:$id:$service"
            val glyph = when (domain) {
                "light" -> R.drawable.ic_light
                "climate" -> R.drawable.ic_ac
                "cover" -> R.drawable.ic_curtain
                "media_player" -> R.drawable.ic_speaker
                "fan" -> R.drawable.ic_fan
                "switch", "input_boolean" -> R.drawable.ic_power
                null -> when (i) {
                    0 -> R.drawable.ic_light
                    1 -> R.drawable.ic_ac
                    2 -> R.drawable.ic_curtain
                    else -> R.drawable.ic_speaker
                }
                else -> R.drawable.ic_home
            }
            val tint = when (domain) {
                "light" -> 0xFFFFCA61.toInt()
                "climate" -> if (st?.state == "heat") C.ORANGE else 0xFF5CC8FF.toInt()
                "cover" -> 0xFF9D8CFF.toInt()
                else -> C.GREEN
            }
            val name = when {
                id != null -> b.name(id, st)
                b.home == null && b.favorites.isEmpty() -> listOf("主灯","温控","窗帘","音箱")[i]
                else -> "添加设备"
            }
            val status = when {
                id == null -> "未绑定"
                !online -> "未连接"
                st == null -> "未找到"
                domain == "light" -> lightStatus(st)
                domain == "media_player" -> mediaStatus(st)
                domain == "climate" && active -> modeName(st.state) + " " + targetTempText(st)
                domain == "cover" && active -> st.attrNumber("current_position")?.let {
                    "开 · ${it.roundToInt()}%"
                } ?: DeviceCatalog.status(st)
                else -> DeviceCatalog.status(st)
            }
            drawNode(canvas, key, if (i % 2 == 0) xL else xR, if (i < 2) yT else yB,
                tint, name, status, active, glyph, action = {
                    if (deviceFor(key) == id) {
                        when {
                            id == null -> listener?.onOpenSettings()
                            service == null -> listener?.onDevices(id)
                            service == DeviceCatalog.quickService(repo.states.value[id]) ->
                                repo.callService(id.substringBefore('.'), service, id)
                        }
                    }
                }, collect = collect, out = out)
        }

        // scenes
        val sceneIcons = intArrayOf(R.drawable.ic_home, R.drawable.ic_movie, R.drawable.ic_sleep)
        val scenePills = ArrayList<Pill>()
        b.scenes.forEachIndexed { i, id ->
            if (id != null) {
                val st = states[id]
                val nm = (b.aliases[id] ?: st?.friendlyName ?: id.substringAfter('.')).take(5)
                scenePills.add(Pill("s$i:$id", nm, sceneIcons[i % 3], id == lastSceneId) {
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
        val connected = repo.connection.value.kind == ConnKind.CONNECTED
        val onLights = bound.filter { connected && it.state == "on" }
        val avg = if (onLights.isEmpty()) 0 else onLights.map { lightPct(it) }.average().roundToInt()

        if (lightsExpanded || lightsT > 0.001f) {
            drawLightsPanel(canvas, states, b, collect, out)
        } else {
            drawHubBase(canvas)
            setText(dm(14f), C.TEXT2, 0.3f)
            drawCentered(canvas, "灯光", cx, cy - dm(56f), dm(220f))
            setText(dm(43f), C.TEXT, 0.02f, 3)
            drawCentered(canvas, if (!connected) "未连接" else if (bound.isEmpty()) "未绑定" else "${onLights.size} 盏已开", cx, cy - dm(4f), dm(250f))
            drawDivider(canvas, cy + dm(22f))
            setText(dm(13f), 0xFF7F8F9F.toInt(), 0.04f)
            drawCentered(canvas, if (onLights.isEmpty()) "平均亮度 —" else "平均亮度 $avg%", cx, cy + dm(48f), dm(230f))
            setText(dm(11.6f), C.TEXT3, 0.08f)
            drawCentered(canvas, "点此展开 · 上下滑动亮灯调光", cx, cy + dm(76f), dm(200f))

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
                    b.lights.getOrNull(i)?.let { b.name(it, st) } ?: "灯光 ${i + 1}", status, repo.connection.value.kind == ConnKind.CONNECTED && st?.state == "on", R.drawable.ic_light,
                    action = { if (st != null) toggleLight(st) else listener?.onOpenSettings() },
                    collect = collect, out = out
                )
            }
        }

        val ids = bound.filter { DeviceCatalog.available(it) }.map { it.entityId }.distinct()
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
        canvas.drawText(if (repo.connection.value.kind != ConnKind.CONNECTED) "灯光 · 未连接" else if (rows.isEmpty()) "灯光 · 未绑定" else "灯光 · $onCount 盏已开", hx, headerBase, textPaint)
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
                val on = repo.connection.value.kind == ConnKind.CONNECTED && st?.state == "on"
                val rowRect = RectF(left + dm(18f), y, right - dm(18f), y + rowH)
                val pressed = pressedKey == "r$slot"

                fill.style = Paint.Style.FILL
                fill.color = when {
                    on -> argb(if (pressed) 0.36f else 0.22f, 0xFFFFCD54.toInt())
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
                val d = icon(if (on) R.drawable.ic_light_on else R.drawable.ic_light)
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
                val nm = b.name(id, st)
                setText(dm(19f), if (on) C.ON_LABEL else C.LABEL, 0.02f, if (on) 1 else 0)
                textPaint.textAlign = Paint.Align.LEFT
                if (textPaint.measureText(nm) > textMax) {
                    canvas.drawText(TextUtils.ellipsize(nm, textPaint, textMax, TextUtils.TruncateAt.END).toString(), tx, rcy - dm(3f), textPaint)
                } else {
                    canvas.drawText(nm, tx, rcy - dm(3f), textPaint)
                }
                val usable = st != null && st.state != "unavailable" && st.state != "unknown"
                setText(dm(16f), if (on) color else C.LABEL, 0.04f)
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
        val items = climateItems(b)
        if (items.isNotEmpty()) climateIndex = climateIndex.coerceIn(0, items.size - 1) else climateIndex = 0
        val item = items.getOrNull(climateIndex)
        val climate = item?.id?.let { states[it] }
        val hasPresets = !climate?.attrList("preset_modes").isNullOrEmpty()
        val mode = climate?.state ?: "off"
        val offline = item != null && (climate == null || climate.state == "unavailable" || climate.state == "unknown")
        val target = climate?.attrNumber("temperature")

        drawHubBase(canvas)

        // 圆内纵向居中排版：指示点 / 设备名 / 大号目标温度 / 分隔线 / 双列次要指标
        if (items.size > 1) {
            val dotY = cy - dm(94f)
            val d = dm(5.6f)
            val onW = dm(16f)
            val gap = dm(20f)
            val widths = FloatArray(items.size) { i -> if (i == climateIndex) onW else d }
            val totalW = widths.sum() + gap * (items.size - 1)
            var x = cx - totalW / 2f
            fill.shader = null
            fill.style = Paint.Style.FILL
            for (i in items.indices) {
                val w = widths[i]
                fill.color = if (i == climateIndex) C.ACCENT else 0x40FFFFFF
                canvas.drawRoundRect(RectF(x, dotY - d / 2f, x + w, dotY + d / 2f), d / 2f, d / 2f, fill)
                if (collect) {
                    out.add(Hit("cd$i", x + w / 2f, dotY, w / 2f + dm(7f), dm(15f)) { selectClimate(i) })
                }
                x += w + gap
            }
        }

        // 设备名：中等字重、仅名字本身
        setText(dm(15f), 0xFFD3DEE9.toInt(), 0.05f, 1)
        val title = if (item == null) "温控" else b.name(item.id, climate)
        drawEllipsizedCentered(canvas, title, cy - dm(56f), dm(226f))

        val t = if (item != null && !offline) target else null
        if (t != null) {
            // 大号目标温度：细体，单位上提一点做上标感
            val num = fmtTemp(t)
            val unit = "°C"
            val baseline = cy + dm(22f)
            setText(dm(88f), C.TEXT, 0f, 3)
            val wNum = textPaint.measureText(num)
            setText(dm(25f), 0xFF9FB0C2.toInt(), 0f, 1)
            val wUnit = textPaint.measureText(unit)
            val gap = dm(4f)
            val startX = cx - (wNum + gap + wUnit) / 2f
            setText(dm(88f), C.TEXT, 0f, 3)
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(num, startX, baseline, textPaint)
            setText(dm(25f), 0xFF9FB0C2.toInt(), 0f, 1)
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(unit, startX + wNum + gap, baseline - dm(10f), textPaint)
            textPaint.textAlign = Paint.Align.CENTER
        } else if (item == null) {
            setText(dm(34f), C.TEXT3, 0.04f, 3)
            drawCentered(canvas, "未绑定", cx, cy + dm(6f), dm(220f))
        } else if (offline) {
            setText(dm(38f), C.TEXT3, 0.04f, 3)
            drawCentered(canvas, if (climate == null) "不可用" else "离线", cx, cy + dm(10f), dm(220f))
        } else {
            setText(dm(56f), C.TEXT2, 0f, 3)
            drawCentered(canvas, "--", cx, cy + dm(16f), dm(200f))
        }

        // 双列次要指标：上方小标签，下方数值，中缝一条淡竖线；不可用统一显示 --
        if (item != null) {
            drawDivider(canvas, cy + dm(42f))
            val curText = when {
                offline -> "--"
                else -> climate?.attrNumber("current_temperature")?.let { "${fmtTemp(it)}°C" }
                    ?: if (hasPresets) "--" else tempText(states, b)
            }
            val rightLabel = if (hasPresets) "预设" else "湿度"
            val rightText = if (offline) "--" else if (hasPresets) {
                climate?.attrString("preset_mode")?.takeIf { it.isNotBlank() } ?: "—"
            } else {
                climate?.attrNumber("current_humidity")?.let { "${fmtNum(it)}%" } ?: humidityText(states, b)
            }
            fill.shader = null
            fill.style = Paint.Style.FILL
            fill.color = 0x1AFFFFFF
            canvas.drawRect(cx - dm(0.5f), cy + dm(56f), cx + dm(0.5f), cy + dm(94f), fill)
            val pairs = arrayOf("当前" to curText, rightLabel to rightText)
            for (i in 0 until 2) {
                val x = cx + (if (i == 0) -dm(54f) else dm(54f))
                setText(dm(11f), 0xFF7E8D9D.toInt(), 0.14f, 0)
                canvas.drawText(pairs[i].first, x, cy + dm(66f), textPaint)
                setText(dm(14.6f), 0xFFDCE6F0.toInt(), 0.02f, 1)
                canvas.drawText(pairs[i].second, x, cy + dm(90f), textPaint)
            }
        }

        val xs = floatArrayOf(cx - dm(167.2f), cx + dm(167.2f), cx - dm(167.2f), cx + dm(167.2f))
        val ys = floatArrayOf(cy - dm(167.2f), cy - dm(167.2f), cy + dm(167.2f), cy + dm(167.2f))
        // Use only advertised modes. The hub opens the full capabilities list.
        val modes = climate?.attrList("hvac_modes").orEmpty().filter { it != "off" }.distinct()
        val preferred = listOf("cool", "heat", "dry", "fan_only").filter { it in modes }
        val choices = (preferred + (modes - preferred.toSet())).map { it to false } +
            climate?.attrList("preset_modes").orEmpty().distinct().map { it to true }
        if (item != null && !offline) {
            for ((i, choice) in choices.take(4).withIndex()) {
                val (value, preset) = choice
                val active = if (preset) climate?.attrString("preset_mode") == value else mode == value
                val icon = when (value) {
                    "heat" -> R.drawable.ic_heat
                    "dry" -> R.drawable.ic_dry
                    "fan_only" -> R.drawable.ic_fan
                    else -> if (preset) R.drawable.ic_sleep else R.drawable.ic_ac
                }
                drawNode(canvas, "n$i", xs[i], ys[i], if (preset) C.ACCENT else modeColor(value),
                    if (preset) value else modeName(value), if (active) "已选" else if (preset) "预设" else "模式",
                    active, icon, action = {
                        if (preset) setPreset(value) else setHvacMode(value)
                    }, collect = collect, out = out)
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
        val ready = DeviceCatalog.available(media) && repo.connection.value.kind == ConnKind.CONNECTED
        val enable = collect && (ready || b.mediaPlayer == null)
        val inactive = if (b.mediaPlayer == null) "未绑定" else "不可用"

        drawHubBase(canvas)
        setText(dm(13.6f), C.TEXT2, 0.25f)
        drawCentered(canvas, b.mediaPlayer?.let { b.name(it, media) } ?: "音箱", cx, cy - dm(66f), dm(250f))

        val song = media?.takeIf { DeviceCatalog.available(it) }?.attrString("media_title")?.takeIf { it.isNotBlank() }
            ?: (if (b.mediaPlayer == null) "未绑定" else if (!ready) "设备离线" else "未在播放")
        setText(dm(34f), C.TEXT, 0.02f, 1)
        drawCentered(canvas, song, cx, cy - dm(18f), dm(250f))

        val artist = media?.takeIf { ready }?.attrString("media_artist")?.takeIf { it.isNotBlank() }
        val pos = media?.takeIf { ready }?.attrLong("media_position")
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
            canvas, "n0", xs[0], ys[0], C.GREEN, "上一首", if (ready) "切歌" else inactive, false, R.drawable.ic_prev,
            action = { if (media != null) repo.callService("media_player", "media_previous_track", media.entityId) else listener?.onOpenSettings() },
            collect = enable, out = out
        )
        drawNode(
            canvas, "n1", xs[1], ys[1], C.GREEN, if (playing) "暂停" else "播放", mediaStatus(media), playing,
            if (playing) R.drawable.ic_pause else R.drawable.ic_play,
            action = { if (media != null) repo.callService("media_player", "media_play_pause", media.entityId) else listener?.onOpenSettings() },
            collect = enable, out = out
        )
        val vol = media?.attrNumber("volume_level")?.let { (it * 100).roundToInt().coerceIn(0, 100) }
        drawNode(
            canvas, "n2", xs[2], ys[2], C.GREEN, "音量", if (!ready) inactive else if (vol == null) "调节" else "$vol%", false, R.drawable.ic_vol,
            action = { if (media != null) listener?.onDevices(media.entityId) else listener?.onOpenSettings() },
            collect = enable, out = out
        )
        drawNode(
            canvas, "n3", xs[3], ys[3], C.GREEN, "下一首", if (ready) "切歌" else inactive, false, R.drawable.ic_next,
            action = { if (media != null) repo.callService("media_player", "media_next_track", media.entityId) else listener?.onOpenSettings() },
            collect = enable, out = out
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

        if (tempS == null || tempS.state.toDoubleOrNull()?.isFinite() != true) {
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
        drawCentered(canvas, if (DeviceCatalog.available(tempS)) "$hm 接收 · 空气 $aq" else "温度暂无数据", cx, cy + dm(60f), dm(250f))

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
        if (page == CLOCK) return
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
            0, 6 -> connText
            1 -> {
                val on = lightsOf(b, states).filterNotNull().count { it.state == "on" }
                if (conn.kind == ConnKind.CONNECTED) "灯光 · $on/${b.lights.filterNotNull().size} 开" else "灯光 · $connText"
            }
            2 -> {
                val items = climateItems(b)
                val idx = climateIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
                val cur = items.getOrNull(idx)
                val c = cur?.id?.let { states[it] }
                // 胶囊只放通用序号与状态，设备类型/名字交给中心标题，避免「空调」重复多次
                val label = if (items.size > 1) "温控 ${idx + 1}/${items.size}" else "温控"
                val status = when {
                    cur == null -> "未绑定"
                    c == null || c.state == "unavailable" || c.state == "unknown" -> "离线"
                    c.state == "off" -> "已关"
                    else -> "${modeName(c.state)} ${targetTempText(c)}"
                }
                "$label · $status"
            }
            3 -> "音箱 · ${mediaStatus(b.mediaPlayer?.let { states[it] })}"
            else -> "环境 · $connText"
        }
        val title = pages[pageIndex].title
        drawChip(canvas, dotColor, if (title.isBlank() || page == 0 || page == 6) chipText else "$title · $connText", collect, out)
        if (pageCount > 1) {
            drawArrows(canvas, collect, out)
            drawDots(canvas, collect, out)
        }
        if (collect) {
            if (animator == null) out.add(Hit("hub", cx, cy, dm(150f), dm(150f)) {
                if (page == 6) listener?.onDevices(pages[pageIndex].entity)
                if (page == 0) listener?.onDevices()
                if (page == 2) currentClimate()?.let { listener?.onDevices(it.first.id) } ?: listener?.onOpenSettings()
                if (page == 3) listener?.onDevices(b.mediaPlayer)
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
        setText(dm(15.5f), 0xFFB9C6D4.toInt(), 0.04f)
        val title = TextUtils.ellipsize(text, textPaint, dm(319f), TextUtils.TruncateAt.END).toString()
        val tw = textPaint.measureText(title)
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

        setText(dm(15.5f), 0xFFB9C6D4.toInt(), 0.04f)
        textPaint.textAlign = Paint.Align.LEFT
        val fm = textPaint.fontMetrics
        canvas.drawText(title, rect.left + padH + dot + gap, chipY - (fm.ascent + fm.descent) / 2f, textPaint)
        textPaint.textAlign = Paint.Align.CENTER

        if (collect) {
            out.add(Hit("chip", rect.centerX(), chipY, totalW / 2f + dm(8f), h / 2f + dm(14f)) { listener?.onOpenSettings() })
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
                out.add(Hit(key, ax, cy, dm(32f), dm(32f)) { setPage(pageIndex + if (i == 0) -1 else 1) })
            }
        }
    }

    private fun drawDots(canvas: Canvas, collect: Boolean, out: MutableList<Hit>) {
        val y = cy + dm(334f)
        val scale = min(1f, 280f / (pageCount * 15.2f + 14.4f))
        val h = dm(7.2f) * scale
        val onW = dm(21.6f) * scale
        val gap = dm(8f) * scale
        fun amount(i: Int): Float {
            val distance = abs(i - offset) % pageCount
            return (1f - min(distance, pageCount - distance)).coerceIn(0f, 1f)
        }
        val widths = FloatArray(pageCount) { i -> h + (onW - h) * amount(i) }
        val total = widths.sum() + gap * (pageCount - 1)
        var x = cx - total / 2f
        fill.style = Paint.Style.FILL
        for (i in 0 until pageCount) {
            val w = widths[i]
            val rect = RectF(x, y - h / 2f, x + w, y + h / 2f)
            fill.shader = null
            fill.color = argb(0.22f + 0.78f * amount(i), if (amount(i) > 0f) C.ACCENT else C.TEXT)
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
        when {
            repo.connection.value.kind != ConnKind.CONNECTED -> "未连接"
            s.state == "on" && s.attrNumber("brightness") != null -> "已开 · ${lightPct(s)}%"
            else -> DeviceCatalog.status(s)
        }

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
        "unavailable", "unknown" -> "不可用"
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

    private fun cycleBrightness(st: HassState) {
        if (DeviceCatalog.actions(st).none { "brightness_pct" in it.data }) {
            listener?.onToast("设备未提供调光能力")
            return
        }
        val cur = if (st.state == "on") lightPct(st) else 0
        val next = intArrayOf(25, 50, 75, 100).firstOrNull { it > cur } ?: 25
        repo.callService("light", "turn_on", st.entityId, mapOf("brightness_pct" to next))
    }

    private data class ClimateItem(val id: String)

    private fun climateItems(b: EntityBindings = repo.bindings.value): List<ClimateItem> =
        b.climateIds().map { ClimateItem(it) }

    private fun currentClimate(): Pair<ClimateItem, HassState?>? {
        val items = climateItems()
        if (items.isEmpty()) return null
        val item = items[climateIndex.coerceIn(0, items.size - 1)]
        return item to repo.states.value[item.id]
    }

    private fun selectClimate(idx: Int) {
        val items = climateItems()
        if (idx !in items.indices || idx == climateIndex) return
        climateIndex = idx
        invalidate()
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
        val min = st.attrNumber("min_temp") ?: return
        val max = st.attrNumber("max_temp") ?: return
        if (max < min) return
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
        private const val HOLD_MS = 480L
        private const val CLOCK = 5

    }
}
