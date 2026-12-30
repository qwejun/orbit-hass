package com.orbit.hass.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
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
import android.view.animation.OvershootInterpolator
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.drawable.DrawableCompat
import com.orbit.hass.R
import com.orbit.hass.data.PageSlide
import com.orbit.hass.data.PrinterInfo
import com.orbit.hass.data.VacuumInfo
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
import kotlin.math.pow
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

    // 打印开始自动切到打印机页：记录上次观察到的“正在打印”状态与待处理的跳转
    private var printerWasRunning: Boolean? = null
    private var printerJumpPending = false

    /**
     * 每次状态刷新时调用。从不打印变为打印（或首次连上时已在打印）时置待跳转，
     * 等界面空闲（非待机、未拖动、未弹选择器）后再翻到打印机页，避免和手势/弹层抢。
     */
    fun onPrinterStates(states: Map<String, HassState>, canJump: Boolean) {
        val p = PrinterInfo.find(states)
        if (p == null) {
            printerWasRunning = false
            return
        }
        if (p.running && printerWasRunning != true) printerJumpPending = true
        printerWasRunning = p.running
        if (!printerJumpPending) return
        if (!canJump || standby || drag != null || picker != null) return
        val idx = pages.indexOfFirst { it.code == 7 }
        printerJumpPending = false
        if (idx < 0 || idx == pageIndex) return
        setPage(idx, animate = true)
    }

    // 清扫开始时自动切到扫地机页：只有触发瞬间正停在待机界面才跳，正在操作/浏览其他页面不打断
    private var vacuumWasCleaning: Boolean? = null

    fun onVacuumStates(states: Map<String, HassState>, canJump: Boolean) {
        val v = VacuumInfo.find(states)
        if (v == null) {
            vacuumWasCleaning = false
            return
        }
        val started = v.cleaning && vacuumWasCleaning != true
        vacuumWasCleaning = v.cleaning
        if (!started) return
        if (!canJump || !inStandby || drag != null || picker != null) return
        val idx = pages.indexOfFirst { it.code == 8 }
        if (idx < 0) return
        standby = false
        if (idx == pageIndex) {
            invalidate()
            return
        }
        setPage(idx, animate = true)
    }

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
        cancelHomeSpin()
        homeDrag = null
        homePickIdx = null
        resetHomeCard()
        handler.removeCallbacks(homePulse)
    }

    private var offset = 0f
    private var animator: ValueAnimator? = null
    private var pressedKey: String? = null
    private var lastSceneId: String? = null

    // 灯光页：点「N 盏已开」展开为灯光列表
    private var lightsExpanded = false
    private var lightsT = 0f
    private var lightsAnim: ValueAnimator? = null

    // 扫地机页：仪表/地图视图与一键程序面板（仅运行期状态）
    private var vacMapMode = false
    private var vacMapBitmap: Bitmap? = null
    private var vacMapKey: String? = null
    private var vacProgramsOpen = false
    private var vacProgramsPage = 0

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
    // 打印机/扫地机页动效约 30fps 刷新（刻度流光、进度流光）
    private val printerTick = Runnable { invalidate() }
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
    // 60 根刻度线的方向预计算一次，避免每帧 58 次三角函数
    private val tickCos = FloatArray(60)
    private val tickSin = FloatArray(60)

    init {
        // Keep the dial on the window canvas without a cached hardware layer.
        setLayerType(LAYER_TYPE_NONE, null)
        isClickable = true
        for (i in 0 until 60) {
            val a = Math.toRadians((i * 6f - 90f).toDouble())
            tickCos[i] = cos(a).toFloat()
            tickSin[i] = sin(a).toFloat()
        }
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
        if (t != pageIndex) {
            // 翻页离开全屋：清掉选中与旋转动画，回来时直接显示全屋在线数
            cancelHomeSpin()
            homeDrag = null
            homePickIdx = null
            resetHomeCard()
            handler.removeCallbacks(homePulse)
            collapseLightsImmediate()
            vacProgramsOpen = false
        }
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
        vacProgramsOpen = false
        resetTouch()
        cancelHomeSpin()
        homeDrag = null
        homePickIdx = null
        resetHomeCard()
        handler.removeCallbacks(homePulse)
        collapseLightsImmediate()
        setPage(startIndex, false)
        standby = true
        hits = emptyList()
        invalidate()
    }

    fun handleBack(): Boolean {
        if (picker != null) { dismissPicker(); return true }
        if (vacProgramsOpen) { vacProgramsOpen = false; invalidate(); return true }
        if (lightsExpanded) {
            setLightsExpanded(false)
            return true
        }
        if (!standby && page == 0 && pageIndex == 0 && homePickIdx != null) {
            dismissHomePick()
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
        if (key.startsWith("hc:")) {
            val id = key.removePrefix("hc:")
            return if (id == "vacuum" || id == "printer") null else id
        }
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
        if (page == 9 && key.startsWith("rm:")) {
            val spec = pages[pageIndex]
            if (pages != b.pages) return null
            return spec.slots.getOrNull(key.removePrefix("rm:").toIntOrNull() ?: return null)
        }
        if (page == 9 && key.startsWith("rp:")) {
            val spec = pages[pageIndex]
            if (pages != b.pages) return null
            return roomLightIds(spec).getOrNull(key.removePrefix("rp:").toIntOrNull() ?: return null)
        }
        return null
    }

    /** 热区命中优先级：0 具体控件，1 卡片整块，2 背景/取消选中；同级按离中心最近 */
    private fun hitPriority(key: String): Int = when (key) {
        "hub", "backdrop", "homeBg", "homeDismiss" -> 2
        "homeCardBlank" -> 1
        else -> 0
    }

    private fun sameTarget() = deviceFor(pressedKey) == pressedId &&
        (pressedId == null || pressedState == repo.states.value[pressedId]?.state)

    private fun resetTouch() {
        endPress()
        drag = null
        homeDrag = null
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
        cancelHomeSpin()
        homeDrag = null
        homePickIdx = null
        resetHomeCard()
        handler.removeCallbacks(homePulse)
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
                // 命中优先级：具体控件 > 卡片整块 > 背景/取消选中；同级按离中心最近
                val hit = hits.filter { it.contains(event.x, event.y, 1.08f) }
                    .minByOrNull { hitPriority(it.key) * 1_000_000f + hypot(event.x - it.centerX, event.y - it.centerY) }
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
                // 首页旋转环：按在环带上时，拖动旋转整环；轻点圆点则转到顶部并选中
                if (page == 0 && animator == null && offset == pageIndex.toFloat()) {
                    val hcy = homeHcy()
                    val rr = hypot(event.x - cx, event.y - hcy)
                    if (rr >= homeRIn() - dm(16f) && rr <= homeROut() + dm(18f)) {
                        val ang = Math.toDegrees(Math.atan2((event.y - hcy).toDouble(), (event.x - cx).toDouble())).toFloat()
                        cancelHomeSpin()
                        hideHomeCardNow()
                        homeDrag = HomeDrag(ang, event.x, event.y, SystemClock.uptimeMillis(), homeDotAt(event.x, event.y))
                    } else if (hit?.key == "homeCardSlider" && homeCardAnim > 0.55f) {
                        // 灯卡片亮度滑条：按住即开始调光，拖动时实时预览（节流发服务）
                        val cell = homePickedCell()
                        val cst = cell?.let { repo.states.value[it.id] }
                        if (cell != null && cst != null && homeCardHasSlider(cell, cst)) {
                            endPress()
                            drag = null
                            downHit = null
                            pressedKey = null
                            homeSliderActive = true
                            homeSliderId = cell.id
                            homeSliderLastAt = 0L
                            homeSliderLastPct = -1
                            setHomeSlider(event.x, false)
                        }
                    }
                }
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (homeSliderActive && page == 0) {
                    if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                        setHomeSlider(event.x, true)
                        return true
                    }
                    setHomeSlider(event.x, false)
                    homeSliderActive = false
                    homeSliderId = null
                    invalidate()
                    return true
                }
                val hd = homeDrag
                if (hd != null && page == 0) {
                    if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                        val hcy = homeHcy()
                        val ang = Math.toDegrees(Math.atan2((event.y - hcy).toDouble(), (event.x - cx).toDouble())).toFloat()
                        val d = angDiff(ang, hd.lastAngle)
                        hd.lastAngle = ang
                        if (abs(d) <= 30f) {
                            hd.total += d
                            if (!hd.moved) {
                                val far = hypot(event.x - hd.x0, event.y - hd.y0) > dm(14f)
                                if (abs(hd.total) >= 4f || far) {
                                    hd.moved = true
                                    handler.removeCallbacks(longPressRunnable)
                                    longPressAction = null
                                    pressedKey = null
                                    downHit = null
                                }
                            }
                            if (hd.moved) {
                                val now = SystemClock.uptimeMillis()
                                val dt = (now - hd.lastT).coerceAtLeast(4L)
                                hd.lastT = now
                                val prev = homeRot
                                homeRot += d
                                val v = (homeRot - prev) / dt
                                hd.vel = 0.65f * hd.vel + 0.35f * v
                                val n = homeModelCache?.cells?.size ?: 0
                                if (n > 0) homePickIdx = homeFocusIndex(homeRot, n)
                                invalidate()
                                return true
                            }
                        }
                    } else {
                        // ACTION_UP
                        if (hd.moved) {
                            snapHomeRing(hd.vel)
                            homeDrag = null
                            resetTouch()
                            invalidate()
                            return true
                        } else {
                            val idx = hd.downIndex
                            homeDrag = null
                            if (idx != null && sameTarget()) focusHomeCell(idx)
                            else if (homePickIdx != null) homeSettleAt = SystemClock.uptimeMillis() + 120L
                            resetTouch()
                            invalidate()
                            return true
                        }
                    }
                }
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
                            // 同一个 key 可能对应多个热区（如扇区盘的多段弧带共用 hs:房间名），
                            // 必须找真正包含落点的那个，不能只按 key 取第一个
                            val hit = hits.firstOrNull { it.key == pressedKey && it.contains(event.x, event.y, 1.25f) }
                            if (hit != null && sameTarget()) hit.action()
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
                homeSliderActive = false
                homeSliderId = null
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
        if (hit.key == "chip") return { listener?.onOpenSettings() }
        // 灯光页中心是「灯光 · N 盏已开」的展开/收起按钮，长按不弹设置（避免误触跳全屏）
        // 房间页中心同理：点开该房间的灯光列表，长按也不弹设置
        if (hit.key == "hub") return if (page == 1 || page == 9) null else ({ listener?.onOpenSettings() })
        if (page == 9 && hit.key.startsWith("rm:")) {
            val id = deviceFor(hit.key) ?: return null
            return { if (deviceFor(hit.key) == id) listener?.onDevices(id) }
        }
        if (page == 9 && hit.key.startsWith("rp:")) {
            val idx = hit.key.removePrefix("rp:").toIntOrNull() ?: return null
            return {
                val spec = repo.bindings.value.pages.getOrNull(pageIndex)
                val id = spec?.let { roomLightIds(it).getOrNull(idx) }
                val st = id?.let { repo.states.value[it] }
                if (st != null) cycleBrightness(st)
            }
        }
        if (page == 6 && hit.key.startsWith("fn:")) {
            val spec = pages[pageIndex]
            val slot = hit.key.substringAfter(':').substringBefore(':').toInt()
            return { if (pages[pageIndex] == spec && pages == repo.bindings.value.pages) changeFunction(spec, slot) }
        }
        if (hit.key.startsWith("hc:")) {
            return when (hit.key.removePrefix("hc:")) {
                "vacuum" -> {
                    val ent = VacuumInfo.find(repo.states.value)?.entityId
                    if (ent == null) null else ({ if (deviceFor(hit.key) == null) listener?.onDevices(ent) })
                }
                "printer" -> null
                else -> {
                    val id = deviceFor(hit.key) ?: return null
                    {
                        // 轻点进详情，长按做快捷开关（灯/开关/温控/窗帘/媒体）
                        if (deviceFor(hit.key) == id) {
                            val live = repo.states.value[id]
                            if (live != null && DeviceCatalog.available(live) &&
                                repo.connection.value.kind == ConnKind.CONNECTED) {
                                toggleRoomEntity(live)
                            } else {
                                listener?.onToast("设备暂不可用")
                            }
                        }
                    }
                }
            }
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
                if (st != null) cycleBrightness(st)
                else listener?.onToast(if (id == null) "未绑定灯光" else "灯光暂不可用")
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
        // 全屋页是全屏设备环：不画整屏 60 根背景刻度，避免环外一圈刻度与旋转环抢视觉
        if (standby || PageSlide.first(offset) != 0) drawTicks(canvas)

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

    // 背景与中心球底的全屏径向渐变：尺寸不变时缓存复用，不再每帧 new RadialGradient
    private var bgKeyW = -1f
    private var bgKeyH = -1f
    private var bgShaderA: RadialGradient? = null
    private var bgShaderB: RadialGradient? = null
    private var hubShaderU = -1f
    private var hubShaderA: RadialGradient? = null
    private var hubShaderB: RadialGradient? = null

    private fun drawBackground(canvas: Canvas, w: Float, h: Float) {
        val m = min(w, h)
        if (bgShaderA == null || bgKeyW != w || bgKeyH != h) {
            bgKeyW = w
            bgKeyH = h
            bgShaderA = RadialGradient(
                cx, cy - m * 0.10f, m * 0.78f,
                intArrayOf(0xFF1B2330.toInt(), 0xFF0E131A.toInt(), 0xFF070A0E.toInt()),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            bgShaderB = RadialGradient(
                cx, cy - dm(290f), dm(280f),
                intArrayOf(0x1A5A96FF, 0x00000000),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        fill.style = Paint.Style.FILL
        fill.shader = null
        fill.color = C.BG_EDGE
        canvas.drawRect(0f, 0f, w, h, fill)
        fill.shader = bgShaderA
        canvas.drawRect(0f, 0f, w, h, fill)
        fill.shader = bgShaderB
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
            // 12 点方位（正上方）不画刻度：那一根竖线在时钟页顶上像多出来的“1”，整圈也不缺它
            // 6 点方位让位给麦克风小图标（底部页点下方），同样不画
            if (i == 0 || i == 30) continue
            // 3/6/9 三个整点刻度加长加点亮，与 5 分钟刻度形成层次
            val quarter = i % 15 == 0
            val major = i % 5 == 0
            val r1 = dm(when { quarter -> 350f; major -> 358f; else -> 370f })
            val r2 = dm(380f)
            val c = tickCos[i]
            val s = tickSin[i]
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
            7 -> drawPrinter(canvas, states, collect, out)
            8 -> drawVacuum(canvas, states, collect, out)
            9 -> drawRoom(canvas, states, b, spec, collect, out)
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
        if (hubShaderA == null || hubShaderU != u) {
            hubShaderU = u
            hubShaderA = RadialGradient(
                cx, cy, r * 1.55f,
                intArrayOf(0x1F5A96FF, 0x00000000),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            hubShaderB = RadialGradient(
                cx, cy - r * 0.36f, r * 1.9f,
                intArrayOf(0x3D4A76AC, 0xB8121820.toInt()),
                floatArrayOf(0f, 0.72f),
                Shader.TileMode.CLAMP
            )
        }
        fill.style = Paint.Style.FILL
        fill.shader = hubShaderA
        canvas.drawCircle(cx, cy, r * 1.55f, fill)
        fill.shader = hubShaderB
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

    // ---------------------------------------------------- home overview: spinning device ring

    private data class HomeCell(
        val key: String,
        val id: String,
        val name: String,
        val iconRes: Int?,
        val color: Int,
        val online: Boolean,
        val active: Boolean,
        val special: Int = 0, // 1 = vacuum, 2 = printer (自绘图标)
        val group: String = ""
    )

    /** 手指按在圆环上拖动旋转 */
    private class HomeDrag(
        var lastAngle: Float,
        val x0: Float,
        val y0: Float,
        var lastT: Long,
        val downIndex: Int?,
        var moved: Boolean = false,
        var total: Float = 0f,
        var vel: Float = 0f
    )

    /** 全屋清单：只在设备状态/绑定真正变化时重建，旋转动画每帧复用 */
    private class HomeModel(val cells: List<HomeCell>)

    private var homeRot = 0f              // 整环旋转角（度）：设备 i 的角度 = -90 + i*step + homeRot
    private var homePickIdx: Int? = null  // 当前选中（对准顶部焦点）的设备下标
    private var homeDrag: HomeDrag? = null
    private var homeSpin: ValueAnimator? = null

    private var homeModelCache: HomeModel? = null
    private var homeModelStates: Map<String, HassState>? = null
    private var homeModelBindings: EntityBindings? = null
    private var homeModelConnected = false

    // 径向/线性渐变按尺寸与颜色缓存（原点固定半径，绘制时用画布平移缩放定位），避免每帧新建
    private var homeCacheU = 0f
    private val homeGlowCache = HashMap<Int, RadialGradient>()
    private val homeCenterGlowCache = HashMap<Int, RadialGradient>()
    private val homeIconGlowCache = HashMap<Int, RadialGradient>()
    private val homeBeamCache = HashMap<Int, LinearGradient>()
    private var homeHaloGrad: RadialGradient? = null
    private var homeHaloR = 0f
    private val homeRect = RectF()

    // 选中态的呼吸/涟漪：轻量节拍刷新（约 16fps）；静止且没有选中时不刷新
    private val homePulse = Runnable {
        if (!standby && page == 0 && pageIndex == 0 && homePickIdx != null &&
            offset == pageIndex.toFloat() && animator == null) invalidate()
    }

    // 1.9.28 全屏环：麦克风收进环内后不再给环形底留位，环径放大到 768 逻辑（96% 屏宽），贴圆屏可视边
    private fun homeHcy(): Float = cy
    private fun homeRMid(): Float = dm(330f)
    private fun homeBandW(): Float = dm(108f)

    /** 全屋全屏环页：麦克风收进环内底部（VoiceView 据此移动麦克风图标与触控区） */
    val homeMicInside: Boolean get() = !standby && page == 0
    private fun homeRIn(): Float = homeRMid() - homeBandW() / 2f
    private fun homeROut(): Float = homeRMid() + homeBandW() / 2f

    private fun homeStep(n: Int): Float = 360f / n
    private fun homeDotAngle(i: Int, n: Int): Float = -90f + i * homeStep(n) + homeRot
    private fun homeFocusIndex(rot: Float, n: Int): Int = floorMod(Math.round(-rot / homeStep(n)), n)

    private fun homeRotFor(k: Int, from: Float, n: Int): Float {
        val step = homeStep(n)
        var t = -k * step
        while (t - from > 180f) t -= 360f
        while (t - from < -180f) t += 360f
        return t
    }

    private fun angDiff(a: Float, b: Float): Float {
        var d = (a - b) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }

    private fun cancelHomeSpin() {
        val a = homeSpin
        homeSpin = null
        a?.cancel()
    }

    private fun blendWhite(color: Int, t: Float): Int {
        val r = (color shr 16 and 0xFF)
        val g = (color shr 8 and 0xFF)
        val b = (color and 0xFF)
        val rr = (r + (255 - r) * t).toInt().coerceIn(0, 255)
        val gg = (g + (255 - g) * t).toInt().coerceIn(0, 255)
        val bb = (b + (255 - b) * t).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
    }

    /** 让整环转到 target：带轻微回弹吸附；lockPick=true 时中心直接锁定目标设备（点圆点），否则选中随焦点变化（拖动） */
    private fun spinHomeRing(target: Float, minDur: Int, maxDur: Int, baseDur: Int, step: Float, lockPick: Boolean) {
        val n = homeModelCache?.cells?.size ?: 0
        if (n <= 0) return
        val from = homeRot
        val dist = abs(target - from)
        cancelHomeSpin()
        hideHomeCardNow()
        homePickIdx = homeFocusIndex(target, n)
        if (dist < 0.01f) {
            homeRot = target
            homeSettleAt = SystemClock.uptimeMillis() + 270L
            homeCardAutoHidden = false
            invalidate()
            return
        }
        val anim = ValueAnimator.ofFloat(from, target)
        anim.duration = (baseDur + dist * 3.2f).toLong().coerceIn(minDur.toLong(), maxDur.toLong())
        // 回弹幅度控制在半格以内，避免过冲时焦点跳到相邻设备
        val tension = (0.82f * step / dist).coerceIn(0.18f, 0.82f)
        anim.interpolator = OvershootInterpolator(tension)
        anim.addUpdateListener {
            if (homeSpin !== it) return@addUpdateListener
            homeRot = it.animatedValue as Float
            if (!lockPick) homePickIdx = homeFocusIndex(homeRot, n)
            invalidate()
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (homeSpin === animation) {
                    homeSpin = null
                    homeRot = target
                    homePickIdx = homeFocusIndex(target, n)
                    homeSettleAt = SystemClock.uptimeMillis() + 270L
                    homeCardAutoHidden = false
                    invalidate()
                }
            }
        })
        homeSpin = anim
        anim.start()
    }

    /** 轻点某个圆点：整环转到它对准顶部并选中 */
    private fun focusHomeCell(idx: Int) {
        val n = homeModelCache?.cells?.size ?: return
        if (idx !in 0 until n) return
        val target = homeRotFor(idx, homeRot, n)
        spinHomeRing(target, 220, 520, 200, homeStep(n), lockPick = true)
        invalidate()
    }

    /** 拖动松手：按速度多滑一段再吸附到整格（设备对准顶部） */
    private fun snapHomeRing(vel: Float) {
        val n = homeModelCache?.cells?.size ?: return
        val step = homeStep(n)
        val target = Math.round((homeRot + vel * 140f) / step) * step
        spinHomeRing(target, 260, 620, 240, step, lockPick = false)
        invalidate()
    }

    private fun dismissHomePick() {
        if (homePickIdx != null) {
            homePickIdx = null
            resetHomeCard()
            handler.removeCallbacks(homePulse)
            invalidate()
        }
    }

    private fun onHomeCenterTap() {
        val cells = homeModelCache?.cells
        val idx = homePickIdx
        if (idx != null && cells != null && idx in cells.indices) {
            onHomeCellTap(cells[idx])
        } else {
            listener?.onDevices()
        }
    }

    /** 找出按下的位置是否落在某个圆点上 */
    private fun homeDotAt(x: Float, y: Float): Int? {
        val cells = homeModelCache?.cells ?: return null
        val n = cells.size
        if (n <= 0) return null
        val hcy = homeHcy()
        val rMid = homeRMid()
        var best = -1
        var bestD = Float.MAX_VALUE
        for (i in 0 until n) {
            val a = Math.toRadians(homeDotAngle(i, n).toDouble())
            val px = cx + rMid * cos(a).toFloat()
            val py = hcy + rMid * sin(a).toFloat()
            val d = hypot(x - px, y - py)
            if (d <= dm(50f) && d < bestD) {
                bestD = d
                best = i
            }
        }
        return if (best >= 0) best else null
    }

    /** 取缓存的首页清单：设备状态、绑定或连接状态没变就复用上次结果 */
    private fun homeModel(states: Map<String, HassState>, b: EntityBindings): HomeModel {
        val connected = repo.connection.value.kind == ConnKind.CONNECTED
        val cached = homeModelCache
        if (cached != null && homeModelStates === states && homeModelConnected == connected &&
            (homeModelBindings === b || homeModelBindings == b)) return cached
        val cells = homeCells(states, b)
        return HomeModel(cells).also {
            homeModelCache = it
            homeModelStates = states
            homeModelBindings = b
            homeModelConnected = connected
            val pk = homePickIdx
            if (pk != null && pk !in cells.indices) homePickIdx = null
        }
    }

    /** 全屋总览的设备清单：按房间页顺序汇总四角 + 房间灯，再补扫地机和打印机。 */
    private fun homeCells(states: Map<String, HassState>, b: EntityBindings): List<HomeCell> {
        val connected = repo.connection.value.kind == ConnKind.CONNECTED
        val ids = ArrayList<String>()
        val groupOf = HashMap<String, String>()
        val groupsSeen = ArrayList<String>()
        fun add(id: String?, group: String) {
            if (id == null || !id.contains('.')) return
            val dom = id.substringBefore('.')
            if (dom in setOf("sensor", "binary_sensor", "weather", "sun", "scene", "script",
                    "automation", "button", "select", "input_select")) return
            if (id in groupOf) return
            var g = group
            if (!groupsSeen.contains(g)) {
                if (groupsSeen.size >= 8) g = "其他"
                if (!groupsSeen.contains(g)) groupsSeen.add(g)
            }
            ids.add(id)
            groupOf[id] = g
        }
        val hasRooms = b.pages.any { it.kind == "room" }
        for (p in b.pages) if (p.kind == "room") {
            val g = p.title.ifBlank { "房间" }
            p.slots.forEach { add(it, g) }
            p.roomLights.forEach { add(it, g) }
        }
        if (ids.isEmpty()) {
            b.homeIds().forEach { add(it, "全屋") }
            b.lights.forEach { add(it, "全屋") }
            b.climateIds().forEach { add(it, "全屋") }
            add(b.cover, "全屋")
            add(b.mediaPlayer, "全屋")
        }
        val extraGroup = if (hasRooms) "其他" else "全屋"
        val out = ArrayList<HomeCell>()
        for (id in ids) {
            val st = states[id]
            val domain = id.substringBefore('.')
            val lightLike = domain == "light" || (domain == "switch" && isLightEntity(id, st))
            val color = when {
                lightLike -> 0xFFFFB454.toInt()
                domain == "climate" -> if (st?.state == "heat") 0xFFFF9A5C.toInt() else 0xFF4FC3F7.toInt()
                domain == "cover" -> 0xFFA78BFA.toInt()
                domain == "media_player" -> 0xFFFF7EB6.toInt()
                domain == "fan" -> 0xFF5AD8E6.toInt()
                domain == "humidifier" -> 0xFF5AC8FA.toInt()
                domain == "switch" || domain == "input_boolean" -> 0xFF3ED6C4.toInt()
                else -> 0xFF7AA2C8.toInt()
            }
            val iconRes = when {
                lightLike -> R.drawable.ic_light
                domain == "climate" -> R.drawable.ic_ac
                domain == "cover" -> R.drawable.ic_curtain
                domain == "media_player" -> R.drawable.ic_speaker
                domain == "fan" -> R.drawable.ic_fan
                domain == "humidifier" -> R.drawable.ic_dry
                else -> R.drawable.ic_power
            }
            out.add(HomeCell("hc:$id", id, b.name(id, st), iconRes, color,
                connected && DeviceCatalog.available(st), connected && DeviceCatalog.active(st),
                group = groupOf[id].orEmpty()))
        }
        val vac = VacuumInfo.find(states)
        if (vac != null) {
            out.add(HomeCell("hc:vacuum", "vacuum", vac.name.ifBlank { "扫地机" }, null, 0xFF5FD68B.toInt(),
                connected && !vac.offline, connected && vac.cleaning, special = 1, group = extraGroup))
        }
        val pr = PrinterInfo.find(states)
        if (pr != null) {
            // 打印机名来自 printer_name 属性，常是长型号串；放不下就退回「打印机」
            val prName = pr.name.trim().let { if (it.isEmpty() || it.length > 8) "打印机" else it }
            out.add(HomeCell("hc:printer", "printer", prName, null, 0xFF7C9CFF.toInt(),
                connected && !pr.offline, connected && pr.running, special = 2, group = extraGroup))
        }
        return out
    }

    private fun onHomeCellTap(cell: HomeCell) {
        // 中心点开才是进设备详情 / 控制页（旋转环上点圆点只是把它转到焦点）
        when (cell.id) {
            "vacuum" -> {
                val idx = pages.indexOfFirst { it.code == 8 }
                if (idx >= 0) setPage(idx, true) else listener?.onToast("没有扫地机页面")
            }
            "printer" -> {
                val idx = pages.indexOfFirst { it.code == 7 }
                if (idx >= 0) setPage(idx, true) else listener?.onToast("没有打印机页面")
            }
            else -> listener?.onDevices(cell.id)
        }
    }

    private fun homeGlowShader(color: Int): RadialGradient {
        homeGlowCache[color]?.let { return it }
        val base = dm(32f)
        val g = RadialGradient(
            0f, 0f, base * 2.15f,
            intArrayOf(argb(1f, color), argb(0.25f, color), 0x00000000),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        homeGlowCache[color] = g
        return g
    }

    private fun homeHaloShader(): RadialGradient {
        homeHaloGrad?.let { return it }
        val base = dm(32f) * 2f
        val col = 0xFF7DE9DB.toInt()
        val g = RadialGradient(
            0f, 0f, base,
            intArrayOf(argb(1f, col), argb(0.34f, col), 0x00000000),
            floatArrayOf(0f, 0.70f, 1f), Shader.TileMode.CLAMP
        )
        homeHaloGrad = g
        homeHaloR = base
        return g
    }

    private fun homeGlazeShader(cache: HashMap<Int, RadialGradient>, color: Int, radius: Float, alphas: FloatArray): RadialGradient {
        cache[color]?.let { return it }
        val stops = when (alphas.size) {
            2 -> floatArrayOf(0f, 1f)
            else -> floatArrayOf(0f, 0.55f, 1f)
        }
        val colors = IntArray(alphas.size) { i -> if (i == alphas.size - 1) 0x00000000 else argb(alphas[i], color) }
        val g = RadialGradient(0f, 0f, radius, colors, stops, Shader.TileMode.CLAMP)
        cache[color] = g
        return g
    }

    private fun homeBeamShader(color: Int): LinearGradient {
        homeBeamCache[color]?.let { return it }
        val hcy = homeHcy()
        val topY = hcy - homeRIn() + dm(2f)
        val botY = hcy - dm(172f)
        val g = LinearGradient(
            0f, topY, 0f, botY,
            intArrayOf(argb(0.17f, color), 0x00000000), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
        homeBeamCache[color] = g
        return g
    }

    /** 圆环上的设备圆点：深色玻璃球 + 单色图标；已开点亮带柔光，选中放大加发光环/涟漪/玻璃高光。 */
    private fun drawHomeDot(canvas: Canvas, cell: HomeCell, x: Float, y: Float, r: Float, alpha: Float, picked: Boolean, now: Long) {
        val on = cell.online && cell.active
        val white = 0xFFFFFFFF.toInt()
        val color = cell.color
        val glowCol = if (on) color else 0xFF7DE9DB.toInt()
        fill.style = Paint.Style.FILL
        stroke.style = Paint.Style.STROKE
        stroke.shader = null
        fill.shader = null

        if (on) {
            // 已开设备类型色柔光（缓存渐变，按圆点半径缩放）
            val base = dm(32f)
            fill.shader = homeGlowShader(color)
            fill.alpha = ((0.28f + if (picked) 0.10f else 0f) * alpha * 255f).toInt().coerceIn(0, 255)
            val s = r / base
            canvas.save()
            canvas.translate(x, y)
            canvas.scale(s, s)
            canvas.drawCircle(0f, 0f, base * 2.15f, fill)
            canvas.restore()
            fill.alpha = 255
            fill.shader = null
        }
        if (picked) {
            // 选中：两圈扩散涟漪 + 柔光晕 + 发光主环
            val phase = (now % 2200L) / 2200f
            for (k in 0 until 2) {
                val pt = (phase + k * 0.5f) % 1f
                stroke.strokeWidth = dm(2.6f * (1f - pt) + 0.6f)
                stroke.color = argb(0.45f * (1f - pt) * alpha, 0xFF7DE9DB.toInt())
                canvas.drawCircle(x, y, r + dm(9f) + pt * dm(26f), stroke)
            }
            // 柔光晕
            fill.shader = homeHaloShader()
            val haloR = r + dm(16f)
            val hs = haloR / homeHaloR
            fill.alpha = (0.55f * alpha * 255f).toInt().coerceIn(0, 255)
            canvas.save()
            canvas.translate(x, y)
            canvas.scale(hs, hs)
            canvas.drawCircle(0f, 0f, homeHaloR, fill)
            canvas.restore()
            fill.alpha = 255
            fill.shader = null
            // 主发光环：宽而淡的外层 + 亮环
            stroke.color = argb(0.20f * alpha, glowCol)
            stroke.strokeWidth = dm(7f)
            canvas.drawCircle(x, y, r + dm(8f), stroke)
            stroke.color = argb(0.95f * alpha, glowCol)
            stroke.strokeWidth = dm(3.4f)
            canvas.drawCircle(x, y, r + dm(8f), stroke)
        }

        // 玻璃球体
        if (on) {
            fill.color = argb((0.30f + if (picked) 0.10f else 0f) * alpha, color)
            canvas.drawCircle(x, y, r, fill)
            stroke.strokeWidth = dm(if (picked) 2.8f else 2.2f)
            stroke.color = argb((if (picked) 1f else 0.85f) * alpha, color)
        } else if (cell.online) {
            fill.color = argb((if (picked) 0.16f else 0.075f) * alpha, white)
            canvas.drawCircle(x, y, r, fill)
            stroke.strokeWidth = dm(if (picked) 2.4f else 1.5f)
            stroke.color = argb((if (picked) 0.78f else 0.20f) * alpha, white)
        } else {
            fill.color = argb((if (picked) 0.09f else 0.035f) * alpha, white)
            canvas.drawCircle(x, y, r, fill)
            stroke.strokeWidth = dm(if (picked) 2.2f else 1.4f)
            stroke.color = argb((if (picked) 0.46f else 0.085f) * alpha, white)
        }
        canvas.drawCircle(x, y, r, stroke)

        // 玻璃高光：左上角一道细亮弧，选中时更明显
        val gr = r - dm(3.5f)
        homeRect.set(x - gr, y - gr, x + gr, y + gr)
        stroke.strokeWidth = dm(if (picked) 2.4f else 1.2f)
        stroke.color = argb((if (picked) 0.42f else 0.14f) * alpha, white)
        canvas.drawArc(homeRect, -158f, 54f, false, stroke)

        val glyphColor = when {
            on -> if (cell.iconRes == R.drawable.ic_light) argb(alpha, 0xFFFFE08A.toInt())
                  else argb(alpha, if (picked) blendWhite(color, 0.45f) else color)
            cell.online -> argb((if (picked) 1f else 0.88f) * alpha, if (picked) white else C.LABEL)
            else -> argb((if (picked) 0.95f else 0.55f) * alpha, if (picked) 0xFFD0DCE8.toInt() else 0xFF8896A6.toInt())
        }
        drawHomeGlyph(canvas, cell, x, y, r * 1.12f, glyphColor)
    }

    /** 画设备图标本体（圆点圆内 / 中心详情共用），不含圆底与光晕 */
    private fun drawHomeGlyph(canvas: Canvas, cell: HomeCell, x: Float, y: Float, size: Float, glyphColor: Int) {
        if (cell.special != 0) {
            drawCellGlyph(canvas, cell.special, x, y, size, glyphColor)
        } else if (cell.iconRes != null) {
            val d = icon(cell.iconRes)
            if (d != null) {
                DrawableCompat.setTint(d, glyphColor)
                d.setBounds(
                    (x - size / 2f).roundToInt(), (y - size / 2f).roundToInt(),
                    (x + size / 2f).roundToInt(), (y + size / 2f).roundToInt()
                )
                d.draw(canvas)
            }
        }
    }

    private fun drawCellGlyph(canvas: Canvas, special: Int, x: Float, y: Float, size: Float, color: Int) {
        val s = size / 2f
        fill.style = Paint.Style.FILL
        fill.shader = null
        fill.color = color
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.color = color
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeJoin = Paint.Join.ROUND
        if (special == 1) {
            // 扫地机：圆盘 + 激光头 + 中心按键
            stroke.strokeWidth = (s * 0.20f).coerceAtLeast(1.2f)
            canvas.drawCircle(x, y + s * 0.12f, s * 0.74f, stroke)
            fill.color = color
            canvas.drawCircle(x, y + s * 0.12f, s * 0.20f, fill)
            canvas.drawRoundRect(
                RectF(x - s * 0.28f, y - s * 0.90f, x + s * 0.28f, y - s * 0.44f),
                s * 0.16f, s * 0.16f, fill
            )
        } else if (special == 2) {
            // 打印机：出纸描边 + 机身
            stroke.strokeWidth = (s * 0.18f).coerceAtLeast(1.2f)
            canvas.drawRoundRect(
                RectF(x - s * 0.50f, y - s * 0.86f, x + s * 0.50f, y - s * 0.10f),
                s * 0.10f, s * 0.10f, stroke
            )
            fill.color = color
            canvas.drawRoundRect(
                RectF(x - s * 0.84f, y - s * 0.22f, x + s * 0.84f, y + s * 0.62f),
                s * 0.22f, s * 0.22f, fill
            )
            fill.color = 0x55000000
            canvas.drawRoundRect(
                RectF(x - s * 0.46f, y + s * 0.14f, x + s * 0.46f, y + s * 0.30f),
                s * 0.08f, s * 0.08f, fill
            )
            fill.color = color
        }
        stroke.strokeJoin = Paint.Join.MITER
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.style = Paint.Style.STROKE
    }

    // ---------------- 全屋快捷开关卡（1.9.29）：停稳后弹出，按设备类型给开关/亮度/温度/窗帘/查看
    private data class HomeCardLayout(val x: Float, val y: Float, val w: Float, val h: Float)

    private var homeCardAnim = 0f          // 0 收起 .. 1 完全弹出（弹出时带回弹 overshoot）
    private var homeCardTarget = 0
    private var homeCardT0 = 0L
    private var homeCardFrom = 0f
    private var homeSettleAt = 0L          // 停稳后弹出时刻（uptimeMillis）
    private var homeCardAutoHidden = false
    private var homeLastAct = 0L           // 最近一次与卡片交互，用于 9 秒自动收起
    private var homeCardBusy = false

    private var homeKnobKey: String? = null
    private var homeKnob = 0f
    private var homeKnobTarget = 0f
    private var homeKnobLast = 0L
    private var homeKnobBusy = false

    // 乐观状态：点下去立刻变，等 HA 回来再对齐（过期自动失效）
    private var homePowerId: String? = null
    private var homePowerOn = false
    private var homePowerAt = 0L
    private var homeBrightId: String? = null
    private var homeBrightPct = 0
    private var homeBrightAt = 0L
    private var homeTempId: String? = null
    private var homeTempVal = 0.0
    private var homeTempAt = 0L

    private var homeSliderActive = false
    private var homeSliderId: String? = null
    private var homeSliderLastAt = 0L
    private var homeSliderLastPct = -1

    private var homeCardBgKey = -1f
    private var homeCardBg: LinearGradient? = null
    private var homeCardGloss: LinearGradient? = null

    private fun hideHomeCardNow() {
        homeCardTarget = 0
        homeCardAnim = 0f
        homeCardFrom = 0f
        homeSettleAt = 0L
        homeCardAutoHidden = false
        homeCardBusy = false
        homeKnobBusy = false
        homeSliderActive = false
    }

    private fun resetHomeCard() {
        hideHomeCardNow()
        homeKnobKey = null
        homeKnob = 0f
        homeKnobTarget = 0f
        homeKnobBusy = false
        homePowerId = null
        homeBrightId = null
        homeBrightPct = 0
        homeBrightAt = 0L
        homeTempId = null
        homeTempVal = 0.0
        homeTempAt = 0L
        homeSliderLastAt = 0L
        homeSliderLastPct = -1
    }

    /** 点卡片/操作控件：重置 9 秒自动收起计时 */
    private fun touchHomeCard() {
        homeLastAct = SystemClock.uptimeMillis()
        homeCardAutoHidden = false
        invalidate()
    }

    private fun homePickedCell(): HomeCell? {
        val idx = homePickIdx ?: return null
        return homeModelCache?.cells?.getOrNull(idx)
    }

    private fun homeCardHasSlider(cell: HomeCell, st: HassState?): Boolean {
        if (!cell.online || cell.special != 0 || st == null || st.domain != "light") return false
        return DeviceCatalog.dimmable(st) || st.attrNumber("brightness") != null
    }

    private fun isHomeCover(cell: HomeCell, st: HassState?): Boolean =
        cell.online && cell.special == 0 && st?.domain == "cover"

    private fun isHomeClimate(cell: HomeCell, st: HassState?): Boolean =
        cell.online && cell.special == 0 && st?.domain == "climate"

    private fun isHomeStatusCard(cell: HomeCell, st: HassState?): Boolean {
        if (cell.special != 0) return true
        if (!cell.online) return false
        if (st == null) return true
        return st.domain !in setOf("light", "switch", "input_boolean", "fan", "humidifier", "climate", "cover")
    }

    private fun homeCardLayout(cell: HomeCell, st: HassState?): HomeCardLayout {
        val x = cx - dm(172f)
        val y = homeHcy() - dm(46f)
        val w = dm(344f)
        val h = when {
            !cell.online -> dm(122f)
            homeCardHasSlider(cell, st) || isHomeClimate(cell, st) -> dm(188f)
            isHomeCover(cell, st) -> dm(128f)
            isHomeStatusCard(cell, st) -> dm(122f)
            else -> dm(116f)
        }
        return HomeCardLayout(x, y, w, h)
    }

    private fun homeShownOn(cell: HomeCell, st: HassState?, now: Long): Boolean {
        if (!cell.online) return false
        if (homePowerId == cell.id && now - homePowerAt in 0..1800L) return homePowerOn
        if (cell.id == homeBrightId && now - homeBrightAt in 0..1500L) return true
        return cell.active
    }

    private fun homeShownBrightness(cell: HomeCell, st: HassState?, now: Long): Int {
        if (cell.id == homeBrightId && now - homeBrightAt in 0..2600L) return homeBrightPct.coerceIn(1, 100)
        val b = st?.attrNumber("brightness")
        val pct = if (b != null) ((b / 255.0) * 100.0).roundToInt() else 60
        return if (pct <= 0) 60 else pct.coerceIn(1, 100)
    }

    private fun homeShownTemp(cell: HomeCell, st: HassState?, now: Long): Double =
        if (cell.id == homeTempId && now - homeTempAt in 0..3000L) homeTempVal
        else st?.attrNumber("temperature") ?: 26.0

    private fun toggleHomePower(cell: HomeCell) {
        touchHomeCard()
        val connected = repo.connection.value.kind == ConnKind.CONNECTED
        val st = repo.states.value[cell.id]
        if (!connected || cell.special != 0 || st == null || !DeviceCatalog.available(st)) {
            listener?.onToast("设备暂不可用")
            return
        }
        val now = SystemClock.uptimeMillis()
        val cur = homeShownOn(cell, st, now)
        when (st.domain) {
            "light" -> {
                homePowerId = cell.id
                homePowerOn = !cur
                homePowerAt = now
                repo.callService("light", if (cur) "turn_off" else "turn_on", cell.id)
            }
            "switch", "input_boolean", "fan", "humidifier" -> {
                homePowerId = cell.id
                homePowerOn = !cur
                homePowerAt = now
                repo.callService(st.domain, if (cur) "turn_off" else "turn_on", cell.id)
            }
            "climate" -> {
                homePowerId = cell.id
                homePowerOn = !cur
                homePowerAt = now
                repo.callService("climate", if (cur) "turn_off" else "turn_on", cell.id)
            }
            else -> listener?.onToast("该设备暂不支持快捷开关")
        }
        invalidate()
    }

    private fun homeCoverAction(cell: HomeCell, open: Boolean) {
        touchHomeCard()
        val connected = repo.connection.value.kind == ConnKind.CONNECTED
        val st = repo.states.value[cell.id]
        if (!connected || st == null || !DeviceCatalog.available(st) || st.domain != "cover") {
            listener?.onToast("设备暂不可用")
            return
        }
        val now = SystemClock.uptimeMillis()
        homePowerId = cell.id
        homePowerOn = open
        homePowerAt = now
        repo.callService("cover", if (open) "open_cover" else "close_cover", cell.id)
        invalidate()
    }

    private fun homeTempStep(cell: HomeCell, delta: Double) {
        touchHomeCard()
        val connected = repo.connection.value.kind == ConnKind.CONNECTED
        val st = repo.states.value[cell.id]
        if (!connected || st == null || !DeviceCatalog.available(st) || st.domain != "climate") {
            listener?.onToast("设备暂不可用")
            return
        }
        val now = SystemClock.uptimeMillis()
        val cur = homeShownTemp(cell, st, now)
        val step = st.attrNumber("target_temp_step")?.takeIf { it > 0.0 } ?: 1.0
        val minT = st.attrNumber("min_temp") ?: 16.0
        val maxT = st.attrNumber("max_temp")?.takeIf { it >= minT } ?: 30.0
        val raw = (cur + delta).coerceIn(minT, maxT)
        val snapped = (minT + Math.round((raw - minT) / step) * step).coerceIn(minT, maxT)
        val value = Math.round(snapped * 10.0) / 10.0
        if (abs(value - cur) < 0.001) return
        homeTempId = cell.id
        homeTempVal = value
        homeTempAt = now
        repo.callService("climate", "set_temperature", cell.id, mapOf("temperature" to value))
        invalidate()
    }

    /** throttle=true 时按 110ms 节流发服务（拖动中），false 时立刻发（按下/松手） */
    private fun setHomeSlider(x: Float, throttle: Boolean) {
        val cell = homePickedCell() ?: return
        val st = repo.states.value[cell.id] ?: return
        if (cell.special != 0 || !homeCardHasSlider(cell, st)) return
        val L = homeCardLayout(cell, st)
        val tx = L.x + dm(62f)
        val tw = dm(210f)
        val pct = (((x - tx) / tw) * 100f).roundToInt().coerceIn(1, 100)
        val now = SystemClock.uptimeMillis()
        // 灯当前是关的也算变化：点/拖滑条要能把它点亮
        val changed = homeBrightId != cell.id || homeBrightPct != pct || st.state != "on"
        homeBrightId = cell.id
        homeBrightPct = pct
        homeBrightAt = now
        homeLastAct = now
        homeCardAutoHidden = false
        if (changed && repo.connection.value.kind == ConnKind.CONNECTED) {
            val due = !throttle || now - homeSliderLastAt >= 110L
            if (due && pct != homeSliderLastPct) {
                homeSliderLastAt = now
                homeSliderLastPct = pct
                repo.callService("light", "turn_on", cell.id, mapOf("brightness_pct" to pct))
            }
        }
        invalidate()
    }

    private fun updateHomeKnob(cell: HomeCell, now: Long, on: Boolean): Float {
        val target = if (cell.online && on) 1f else 0f
        if (homeKnobKey != cell.key) {
            homeKnobKey = cell.key
            homeKnob = target
            homeKnobTarget = target
            homeKnobLast = now
            homeKnobBusy = false
            return homeKnob
        }
        homeKnobTarget = target
        val dt = (now - homeKnobLast).coerceIn(1L, 50L) / 1000f
        homeKnobLast = now
        homeKnob += (homeKnobTarget - homeKnob) * min(1f, dt * 16f)
        if (abs(homeKnob - homeKnobTarget) < 0.01f) homeKnob = homeKnobTarget
        homeKnobBusy = abs(homeKnob - homeKnobTarget) > 0.01f
        return homeKnob
    }

    private fun drawHomeCard(canvas: Canvas, cell: HomeCell, st: HassState?, now: Long, on: Boolean) {
        val L = homeCardLayout(cell, st)
        val cym = L.y + L.h / 2f
        val sc = 0.84f + 0.16f * maxOf(0f, homeCardAnim)
        canvas.save()
        canvas.translate(cx, cym)
        canvas.scale(sc, sc)
        canvas.translate(-cx, -cym)

        // 底影（全屏环无模糊阴影，用两层半透明底影模拟悬浮）
        fill.style = Paint.Style.FILL
        fill.shader = null
        fill.alpha = 255
        fill.color = 0x24000000
        homeRect.set(L.x - dm(6f), L.y + dm(8f), L.x + L.w + dm(6f), L.y + L.h + dm(16f))
        canvas.drawRoundRect(homeRect, dm(40f), dm(40f), fill)
        fill.color = 0x33000000
        homeRect.set(L.x - dm(2f), L.y + dm(4f), L.x + L.w + dm(2f), L.y + L.h + dm(10f))
        canvas.drawRoundRect(homeRect, dm(36f), dm(36f), fill)

        // 玻璃底 + 顶部高光（渐变按卡片尺寸/屏幕单位缓存）
        val bgKey = L.h * 100f + u * 10000f + L.y
        if (homeCardBgKey != bgKey || homeCardBg == null) {
            homeCardBgKey = bgKey
            homeCardBg = LinearGradient(
                0f, L.y, 0f, L.y + L.h,
                intArrayOf(0xF024344A.toInt(), 0xF0162334.toInt(), 0xF50C1521.toInt()),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
            homeCardGloss = LinearGradient(
                0f, L.y, 0f, L.y + L.h * 0.5f,
                0x15FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
            )
        }
        val radius = dm(34f)
        homeRect.set(L.x, L.y, L.x + L.w, L.y + L.h)
        fill.style = Paint.Style.FILL
        fill.shader = null
        fill.color = 0xFF0D1725.toInt()
        canvas.drawRoundRect(homeRect, radius, radius, fill)
        fill.shader = homeCardBg
        canvas.drawRoundRect(homeRect, radius, radius, fill)
        fill.shader = null

        path.reset()
        path.addRoundRect(homeRect, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(path)
        fill.shader = homeCardGloss
        canvas.drawRect(L.x, L.y, L.x + L.w, L.y + L.h * 0.5f, fill)
        fill.shader = null
        canvas.restore()

        // 边框：已开用类型色柔光
        stroke.style = Paint.Style.STROKE
        stroke.shader = null
        stroke.strokeCap = Paint.Cap.BUTT
        val bw = dm(1.6f)
        if (on) {
            stroke.strokeWidth = dm(7f)
            stroke.color = argb(0.13f, cell.color)
            homeRect.set(L.x + bw, L.y + bw, L.x + L.w - bw, L.y + L.h - bw)
            canvas.drawRoundRect(homeRect, radius, radius, stroke)
        }
        stroke.strokeWidth = bw
        stroke.color = if (on) argb(0.55f, cell.color) else 0x22FFFFFF
        homeRect.set(L.x + bw / 2f, L.y + bw / 2f, L.x + L.w - bw / 2f, L.y + L.h - bw / 2f)
        canvas.drawRoundRect(homeRect, radius - bw / 2f, radius - bw / 2f, stroke)

        if (!cell.online) {
            drawHomePowerRow(canvas, L, cell, false, 0f, false)
            setText(dm(20f), 0xE68296AC.toInt(), 0.03f)
            val fm = textPaint.fontMetrics
            drawCentered(canvas, "设备离线 · 无法控制", cx, L.y + dm(94f) - (fm.ascent + fm.descent) / 2f, L.w - dm(40f))
        } else if (isHomeCover(cell, st)) {
            drawHomeCoverRow(canvas, L, cell, on)
        } else if (isHomeStatusCard(cell, st)) {
            drawHomeStatusCard(canvas, L, cell, st, on)
        } else {
            val knob = updateHomeKnob(cell, now, on)
            drawHomePowerRow(canvas, L, cell, on, knob, true)
            if (homeCardHasSlider(cell, st)) {
                drawHomeSlider(canvas, L, cell, st, now, on)
            } else if (isHomeClimate(cell, st)) {
                drawHomeClimate(canvas, L, cell, st, now, on)
            }
        }

        canvas.restore()
        fill.style = Paint.Style.FILL
        fill.shader = null
        fill.alpha = 255
        stroke.style = Paint.Style.STROKE
        stroke.shader = null
        stroke.strokeCap = Paint.Cap.ROUND
    }

    private fun drawHomePowerRow(canvas: Canvas, L: HomeCardLayout, cell: HomeCell, on: Boolean, knob: Float, enabled: Boolean) {
        val rowC = if (!enabled) L.y + dm(44f) else if (L.h > dm(150f)) L.y + dm(56f) else L.y + dm(58f)
        val label = when {
            !enabled -> "已离线"
            cell.iconRes == R.drawable.ic_light -> "灯光"
            cell.iconRes == R.drawable.ic_ac -> if (cell.name.contains("空调")) "空调" else "温控"
            else -> "开关"
        }
        setText(dm(26f), when {
            !enabled -> 0xFF77879A.toInt()
            on -> blendWhite(cell.color, 0.55f)
            else -> 0xFFD7E3F0.toInt()
        }, 0.02f, 1)
        textPaint.textAlign = Paint.Align.LEFT
        val fm = textPaint.fontMetrics
        canvas.drawText(label, L.x + dm(30f), rowC - (fm.ascent + fm.descent) / 2f, textPaint)
        textPaint.textAlign = Paint.Align.CENTER

        val tw = dm(108f)
        val th = dm(58f)
        val tx = L.x + L.w - dm(30f) - tw
        val ty = rowC - th / 2f
        val tr = th / 2f
        val k = if (enabled) knob.coerceIn(0f, 1f) else 0f

        fill.style = Paint.Style.FILL
        fill.shader = null
        homeRect.set(tx, ty, tx + tw, ty + th)
        fill.color = if (enabled && on) argb(0.24f + 0.12f * k, cell.color) else 0x12FFFFFF
        canvas.drawRoundRect(homeRect, tr, tr, fill)

        stroke.style = Paint.Style.STROKE
        stroke.shader = null
        stroke.strokeCap = Paint.Cap.BUTT
        if (enabled && on) {
            stroke.strokeWidth = dm(5.5f)
            stroke.color = argb(0.13f, cell.color)
            homeRect.set(tx + dm(2f), ty + dm(2f), tx + tw - dm(2f), ty + th - dm(2f))
            canvas.drawRoundRect(homeRect, tr - dm(2f), tr - dm(2f), stroke)
        }
        stroke.strokeWidth = dm(1.5f)
        stroke.color = if (enabled && on) argb(0.85f, cell.color) else 0x29FFFFFF
        homeRect.set(tx, ty, tx + tw, ty + th)
        canvas.drawRoundRect(homeRect, tr, tr, stroke)

        val kx = tx + dm(30f) + (tw - dm(60f)) * k
        val kr = dm(23f)
        fill.color = 0x33000000
        canvas.drawCircle(kx, rowC + dm(2f), kr, fill)
        fill.color = when {
            !enabled -> 0x66AAB9CA
            on -> 0xFFF4FAFF.toInt()
            else -> 0xFFB7C7D8.toInt()
        }
        canvas.drawCircle(kx, rowC, kr, fill)
        fill.color = 0x3AFFFFFF
        canvas.drawCircle(kx - kr * 0.25f, rowC - kr * 0.3f, kr * 0.5f, fill)
    }

    private fun drawHomeSlider(canvas: Canvas, L: HomeCardLayout, cell: HomeCell, st: HassState?, now: Long, on: Boolean) {
        val ty = L.y + dm(144f)
        val tx = L.x + dm(62f)
        val tw = dm(210f)
        drawHomeGlyph(canvas, cell, L.x + dm(36f), ty, dm(24f), if (on) 0xFFFFE08A.toInt() else 0xFF93A5B9.toInt())

        homeRect.set(tx, ty - dm(5.5f), tx + tw, ty + dm(5.5f))
        fill.style = Paint.Style.FILL
        fill.shader = null
        fill.color = 0x1AFFFFFF
        canvas.drawRoundRect(homeRect, dm(5.5f), dm(5.5f), fill)

        val pct = homeShownBrightness(cell, st, now)
        val fw = maxOf(dm(12f), tw * pct / 100f)
        homeRect.set(tx, ty - dm(5.5f), tx + fw, ty + dm(5.5f))
        fill.shader = LinearGradient(
            tx, 0f, tx + tw, 0f,
            intArrayOf(
                argb(if (on) 0.55f else 0.25f, cell.color),
                argb(if (on) 0.95f else 0.45f, if (on) 0xFFFFE08A.toInt() else cell.color)
            ),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(homeRect, dm(5.5f), dm(5.5f), fill)
        fill.shader = null

        val kx = tx + tw * pct / 100f
        val kr = dm(15f)
        if (on) {
            fill.color = argb(0.26f, 0xFFFFE08A.toInt())
            canvas.drawCircle(kx, ty, kr + dm(5f), fill)
        }
        fill.color = 0x33000000
        canvas.drawCircle(kx, ty + dm(1.5f), kr, fill)
        fill.color = if (on) 0xFFFFF6DC.toInt() else 0xFFB9C7D8.toInt()
        canvas.drawCircle(kx, ty, kr, fill)

        setText(dm(21f), if (on) 0xFFF5E7B4.toInt() else 0xFFA0B1C4.toInt(), 0.02f, 1)
        textPaint.textAlign = Paint.Align.RIGHT
        val fm = textPaint.fontMetrics
        canvas.drawText("$pct%", L.x + L.w - dm(30f), ty - (fm.ascent + fm.descent) / 2f, textPaint)
        textPaint.textAlign = Paint.Align.CENTER
    }

    private fun drawHomeClimate(canvas: Canvas, L: HomeCardLayout, cell: HomeCell, st: HassState?, now: Long, on: Boolean) {
        val cy2 = L.y + dm(144f)
        val r = dm(27f)
        val glyphCol = if (on) 0xFFEAF6FF.toInt() else 0xFFC9D6E4.toInt()
        for (i in 0 until 2) {
            val bx = if (i == 0) L.x + dm(62f) else L.x + L.w - dm(62f)
            fill.style = Paint.Style.FILL
            fill.shader = null
            fill.color = 0x10FFFFFF
            canvas.drawCircle(bx, cy2, r, fill)
            stroke.style = Paint.Style.STROKE
            stroke.shader = null
            stroke.strokeWidth = dm(1.5f)
            stroke.color = 0x2BFFFFFF
            canvas.drawCircle(bx, cy2, r, stroke)
            stroke.strokeWidth = dm(3.2f)
            stroke.strokeCap = Paint.Cap.ROUND
            stroke.color = glyphCol
            val arm = dm(9f)
            canvas.drawLine(bx - arm, cy2, bx + arm, cy2, stroke)
            if (i == 1) canvas.drawLine(bx, cy2 - arm, bx, cy2 + arm, stroke)
        }
        val temp = homeShownTemp(cell, st, now)
        setText(dm(38f), if (on) blendWhite(cell.color, 0.6f) else 0xFFE6EEF6.toInt(), 0.01f, 1)
        val fm = textPaint.fontMetrics
        drawCentered(canvas, "${fmtTemp(temp)}°C", cx, cy2 - (fm.ascent + fm.descent) / 2f, dm(130f))
    }

    private fun drawHomeCoverRow(canvas: Canvas, L: HomeCardLayout, cell: HomeCell, on: Boolean) {
        val bh = dm(60f)
        val bw = dm(150f)
        val by = L.y + dm(34f)
        val cyB = by + bh / 2f
        for (i in 0 until 2) {
            val sel = if (i == 0) on else !on
            val bx = if (i == 0) L.x + dm(22f) else L.x + L.w - dm(22f) - bw
            homeRect.set(bx, by, bx + bw, by + bh)
            fill.style = Paint.Style.FILL
            fill.shader = null
            fill.color = if (sel) argb(0.24f, cell.color) else 0x0EFFFFFF
            canvas.drawRoundRect(homeRect, bh / 2f, bh / 2f, fill)
            stroke.style = Paint.Style.STROKE
            stroke.shader = null
            stroke.strokeCap = Paint.Cap.BUTT
            if (sel) {
                stroke.strokeWidth = dm(5.5f)
                stroke.color = argb(0.14f, cell.color)
                homeRect.set(bx + dm(2f), by + dm(2f), bx + bw - dm(2f), by + bh - dm(2f))
                canvas.drawRoundRect(homeRect, bh / 2f, bh / 2f, stroke)
            }
            stroke.strokeWidth = dm(1.6f)
            stroke.color = if (sel) argb(0.9f, cell.color) else 0x29FFFFFF
            homeRect.set(bx, by, bx + bw, by + bh)
            canvas.drawRoundRect(homeRect, bh / 2f, bh / 2f, stroke)
            setText(dm(27f), if (sel) 0xFFFFFFFF.toInt() else 0xFFB3C3D5.toInt(), 0.03f, 1)
            val fm = textPaint.fontMetrics
            drawCentered(canvas, if (i == 0) "打开" else "关闭", bx + bw / 2f, cyB - (fm.ascent + fm.descent) / 2f, bw - dm(20f))
        }
    }

    private fun drawHomeStatusCard(canvas: Canvas, L: HomeCardLayout, cell: HomeCell, st: HassState?, on: Boolean) {
        val txt = when {
            cell.special == 1 -> if (on) "正在清扫" else "待机"
            cell.special == 2 -> if (on) "打印中" else "空闲"
            st?.domain == "media_player" -> mediaStatus(st)
            else -> DeviceCatalog.status(st)
        }
        setText(dm(32f), if (on) blendWhite(cell.color, 0.45f) else 0xFFE6EEF6.toInt(), 0.01f, 1)
        textPaint.textAlign = Paint.Align.LEFT
        val fm = textPaint.fontMetrics
        val shown = TextUtils.ellipsize(txt, textPaint, dm(190f), TextUtils.TruncateAt.END).toString()
        canvas.drawText(shown, L.x + dm(30f), L.y + dm(61f) - (fm.ascent + fm.descent) / 2f, textPaint)
        textPaint.textAlign = Paint.Align.CENTER
        val bw = dm(102f)
        val bh = dm(58f)
        val bx = L.x + L.w - dm(32f) - bw
        val by = L.y + dm(33f)
        homeRect.set(bx, by, bx + bw, by + bh)
        fill.style = Paint.Style.FILL
        fill.shader = null
        fill.color = 0x0FFFFFFF
        canvas.drawRoundRect(homeRect, bh / 2f, bh / 2f, fill)
        stroke.style = Paint.Style.STROKE
        stroke.shader = null
        stroke.strokeCap = Paint.Cap.BUTT
        stroke.strokeWidth = dm(1.5f)
        stroke.color = 0x2EFFFFFF
        canvas.drawRoundRect(homeRect, bh / 2f, bh / 2f, stroke)
        setText(dm(25f), 0xFFCFE0EF.toInt(), 0.03f, 1)
        val bf = textPaint.fontMetrics
        drawCentered(canvas, "查看", bx + bw / 2f, by + bh / 2f - (bf.ascent + bf.descent) / 2f, bw - dm(16f))
    }

    private fun drawHomeLibrary(canvas: Canvas, yOffset: Float, collect: Boolean, out: MutableList<Hit>) {
        val y = cy + dm(yOffset)
        val pressed = pressedKey == "homeLib"
        val h = dm(36f) * (if (pressed) 0.93f else 1f)
        val w = dm(148f) * (if (pressed) 0.96f else 1f)
        val rect = RectF(cx - w / 2f, y - h / 2f, cx + w / 2f, y + h / 2f)
        fill.style = Paint.Style.FILL
        fill.shader = null
        fill.color = if (pressed) 0x26FFFFFF else 0x12FFFFFF
        canvas.drawRoundRect(rect, h / 2f, h / 2f, fill)
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeWidth = dm(1.1f)
        stroke.color = 0x2EFFFFFF
        canvas.drawRoundRect(rect, h / 2f, h / 2f, stroke)
        setText(dm(15.5f), 0xFFC6D9EE.toInt(), 0.06f, 1)
        drawCentered(canvas, "设备库  ›", cx, y + dm(5.4f), w - dm(14f))
        if (collect) {
            out.add(Hit("homeLib", cx, y, dm(148f) / 2f, dm(36f) / 2f + dm(4f)) { listener?.onDevices() })
        }
    }

    private fun drawOverview(
        canvas: Canvas,
        states: Map<String, HassState>,
        b: EntityBindings,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        val model = homeModel(states, b)
        val cells = model.cells
        if (cells.isEmpty()) {
            drawHubBase(canvas)
            setText(dm(30f), C.TEXT, 0.02f, 1)
            drawCentered(canvas, "还没有设备", cx, cy - dm(22f), dm(240f))
            setText(dm(16f), C.TEXT2, 0.04f)
            drawCentered(canvas, "在网页添加房间页后自动汇总", cx, cy + dm(18f), dm(250f))
            drawHomeLibrary(canvas, 96f, collect, out)
            if (collect) out.add(Hit("homeCenter", cx, cy, dm(160f), dm(160f)) { onHomeCenterTap() })
            return
        }
        if (homeCacheU != u) {
            homeCacheU = u
            homeGlowCache.clear()
            homeCenterGlowCache.clear()
            homeIconGlowCache.clear()
            homeBeamCache.clear()
            homeHaloGrad = null
        }
        if (homePickIdx != null && homePickIdx!! !in cells.indices) homePickIdx = null

        val n = cells.size
        val step = 360f / n
        val hcy = homeHcy()
        val rMid = homeRMid()
        val bandW = homeBandW()
        val rIn = homeRIn()
        val rOut = homeROut()
        val now = SystemClock.uptimeMillis()
        val pick = homePickIdx
        val speed = when {
            homeDrag?.moved == true -> (abs(homeDrag!!.vel) / 0.9f).coerceIn(0f, 1f)
            homeSpin != null -> 0.62f
            else -> 0f
        }

        // 优化状态过期清理
        if (homePowerId != null && now - homePowerAt > 1800L) homePowerId = null
        if (homeTempId != null && now - homeTempAt > 3000L) homeTempId = null
        if (homeBrightId != null && !homeSliderActive && now - homeBrightAt > 2600L) homeBrightId = null
        if (pick == null) {
            homeCardTarget = 0
            homeCardAnim = 0f
            homeCardBusy = false
            homeKnobBusy = false
        }
        // 快捷开关卡状态机：停稳后再等 270ms 弹出（带回弹），拖动/转动立刻收起；9 秒无操作自动收起
        run {
            var open = pick != null && homeDrag == null && homeSpin == null &&
                homeSettleAt > 0L && now >= homeSettleAt && !homeCardAutoHidden
            if (open && homeCardTarget == 1 && now - homeLastAct > HOME_CARD_AUTO_HIDE) {
                homeCardAutoHidden = true
                open = false
            }
            val targetCard = if (open) 1 else 0
            if (targetCard != homeCardTarget) {
                homeCardTarget = targetCard
                homeCardFrom = homeCardAnim
                homeCardT0 = now
                if (targetCard == 1) homeLastAct = now
            }
            if (homeCardTarget == 1) {
                val p = ((now - homeCardT0) / 300f).coerceIn(0f, 1f)
                val c1 = 1.70158f
                val c3 = c1 + 1f
                val e = 1f + c3 * (p - 1f) * (p - 1f) * (p - 1f) + c1 * (p - 1f) * (p - 1f)
                homeCardAnim = homeCardFrom + (1f - homeCardFrom) * e
                homeCardBusy = p < 1f
            } else {
                val p = ((now - homeCardT0) / 150f).coerceIn(0f, 1f)
                homeCardAnim = homeCardFrom * (1f - p * p)
                homeCardBusy = p < 1f
            }
            if (homeCardAnim < 0.002f) homeCardAnim = 0f
        }

        // 1) 完整圆环：无分隔线，深色玻璃底带 + 顶部受光 + 内外细边
        fill.style = Paint.Style.FILL
        fill.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.shader = null
        stroke.strokeCap = Paint.Cap.BUTT
        stroke.strokeWidth = bandW
        stroke.color = 0x0DFFFFFF
        canvas.drawCircle(cx, hcy, rMid, stroke)
        // 顶部受光（转速越快越亮）
        homeRect.set(cx - rMid, hcy - rMid, cx + rMid, hcy + rMid)
        stroke.shader = LinearGradient(
            0f, hcy - rOut, 0f, hcy - rMid + dm(12f),
            argb(0.09f + 0.13f * speed, 0xFFFFFFFF.toInt()), 0x00000000, Shader.TileMode.CLAMP
        )
        canvas.drawArc(homeRect, -138f, 96f, false, stroke)
        stroke.shader = null
        stroke.strokeWidth = dm(1.6f)
        stroke.color = argb(0.12f, 0xFFFFFFFF.toInt())
        canvas.drawCircle(cx, hcy, rOut, stroke)
        stroke.strokeWidth = dm(1.3f)
        stroke.color = argb(0.08f, 0xFFFFFFFF.toInt())
        canvas.drawCircle(cx, hcy, rIn, stroke)

        // 1.9.27 简化刻度：不再画随环转动的设备细刻度（圆点本身就是刻度），只保留速度流光弧
        // 速度流光：转动时贴着环外缘内侧绕行的三段浅青弧（全屏环贴边，放外缘内侧避免被圆屏裁掉）
        if (speed > 0.03f) {
            val sr = rOut - dm(3f)
            homeRect.set(cx - sr, hcy - sr, cx + sr, hcy + sr)
            stroke.strokeWidth = dm(2.8f)
            stroke.color = argb(0.36f * speed, 0xFF7DE9DB.toInt())
            for (k in 0 until 3) {
                val start = homeRot * 1.5f - 90f + k * 120f
                canvas.drawArc(homeRect, start, 10f + 30f * speed, false, stroke)
            }
        }

        // 顶部焦点弧（外柔光 + 亮弧 + 内侧细弧）+ 指向顶部选中圆点的小三角
        val glow = 0.78f + 0.22f * speed
        val focusR = rIn - dm(10f)
        stroke.strokeCap = Paint.Cap.ROUND
        homeRect.set(cx - focusR, hcy - focusR, cx + focusR, hcy + focusR)
        stroke.strokeWidth = dm(11f)
        stroke.color = argb(0.14f * glow, C.ACCENT2)
        canvas.drawArc(homeRect, -98f, 16f, false, stroke)
        stroke.strokeWidth = dm(4.4f)
        stroke.color = argb(0.95f * glow, C.ACCENT2)
        canvas.drawArc(homeRect, -98f, 16f, false, stroke)
        stroke.strokeWidth = dm(1.8f)
        stroke.color = argb(0.30f, C.ACCENT2)
        val innerR = rIn - dm(3f)
        homeRect.set(cx - innerR, hcy - innerR, cx + innerR, hcy + innerR)
        canvas.drawArc(homeRect, -99f, 18f, false, stroke)
        stroke.strokeCap = Paint.Cap.BUTT
        path.reset()
        val tipY = hcy - rIn + dm(4f)
        val baseY = hcy - rIn + dm(18f)
        path.moveTo(cx, tipY)
        path.lineTo(cx - dm(7f), baseY)
        path.lineTo(cx + dm(7f), baseY)
        path.close()
        fill.style = Paint.Style.FILL
        fill.shader = null
        fill.color = argb(glow, C.ACCENT2)
        canvas.drawPath(path, fill)

        // 2) 设备圆点：远小近大 + 离焦点越远越暗；选中项最后画、盖在最上层
        val chord = 2f * rMid * sin(Math.toRadians(step / 2.0)).toFloat()
        val baseDotR = min(dm(38f), (chord / 2f - dm(4f)).coerceAtLeast(dm(14f)))
        for (pass in 0..1) {
            for (i in 0 until n) {
                val isPick = pick == i
                if ((pass == 1) != isPick) continue
                val cell = cells[i]
                val angle = homeDotAngle(i, n)
                val da = abs(angDiff(angle, -90f))
                val k = cos(Math.toRadians((min(da, 180f) / 2f).toDouble())).toFloat()
                val depth = 0.80f + 0.28f * k
                val dimA = 0.44f + 0.30f * k
                val pressed = pressedKey == cell.key
                val pop = if (isPick) 1.22f + 0.025f * sin(now / 480.0).toFloat() else 0.94f
                val r = baseDotR * depth * pop * (if (pressed) 0.92f else 1f)
                val a = Math.toRadians(angle.toDouble())
                val px = cx + rMid * cos(a).toFloat()
                val py = hcy + rMid * sin(a).toFloat()
                drawHomeDot(canvas, cell, px, py, r, if (isPick) 1f else dimA, isPick, now)
                if (collect) {
                    out.add(Hit(cell.key, px, py, baseDotR * 1.16f, baseDotR * 1.16f) { focusHomeCell(i) })
                }
            }
        }

        // 3) 中心：选中设备显示详情；卡片弹出时图标/名字上移让位，中间显示快捷开关卡
        if (pick != null) {
            val cell = cells[pick]
            val st = states[cell.id]
            val on = homeShownOn(cell, st, now)
            val glowCol = if (on) cell.color else 0xFF7DE9DB.toInt()
            val pulse = 0.78f + 0.22f * sin(now / 480.0).toFloat()
            val e = homeCardAnim.coerceIn(0f, 1f)

            // 中心类型色染色（缓慢呼吸）
            fill.style = Paint.Style.FILL
            fill.shader = homeGlazeShader(homeCenterGlowCache, glowCol, dm(290f), floatArrayOf(1f, 0.25f, 0f))
            fill.alpha = ((if (on) 0.20f else 0.12f) * pulse * 255f).toInt().coerceIn(0, 255)
            canvas.save()
            canvas.translate(cx, hcy - dm(64f))
            canvas.drawCircle(0f, 0f, dm(290f), fill)
            canvas.restore()
            fill.alpha = 255
            fill.shader = null

            // 顶部选中圆点向中心图标打下的一束柔光（收短到只铺到图标上方）
            val bTop = hcy - rIn + dm(2f)
            val bBot = hcy - dm(172f)
            path.reset()
            path.moveTo(cx - dm(92f), bTop)
            path.lineTo(cx + dm(92f), bTop)
            path.lineTo(cx + dm(40f), bBot)
            path.lineTo(cx - dm(40f), bBot)
            path.close()
            fill.shader = homeBeamShader(glowCol)
            fill.alpha = (pulse * 255f).toInt().coerceIn(0, 255)
            // 裁到环内侧，光束从内缘干净地起笔、不压到环带上
            canvas.save()
            path.reset()
            path.addCircle(cx, hcy, rIn, Path.Direction.CW)
            canvas.clipPath(path)
            path.reset()
            path.moveTo(cx - dm(92f), bTop)
            path.lineTo(cx + dm(92f), bTop)
            path.lineTo(cx + dm(40f), bBot)
            path.lineTo(cx - dm(40f), bBot)
            path.close()
            canvas.drawPath(path, fill)
            canvas.restore()
            fill.alpha = 255
            fill.shader = null

            // 图标 + 光晕（卡片弹出时上移并缩小，给卡片让位）
            val iconY = hcy - dm(122f) - dm(32f) * e
            val iconSize = dm(78f - 12f * e)
            fill.shader = homeGlazeShader(homeIconGlowCache, glowCol, dm(110f), floatArrayOf(1f, 0.35f, 0f))
            fill.alpha = (pulse * 0.55f * 255f).toInt().coerceIn(0, 255)
            canvas.save()
            canvas.translate(cx, iconY)
            canvas.drawCircle(0f, 0f, dm(110f), fill)
            canvas.restore()
            fill.alpha = 255
            fill.shader = null
            val glyphCol = when {
                on -> if (cell.iconRes == R.drawable.ic_light) 0xFFFFE08A.toInt() else blendWhite(cell.color, 0.35f)
                cell.online -> 0xFFE6EEF6.toInt()
                else -> 0xFF7C8A9A.toInt()
            }
            drawHomeGlyph(canvas, cell, cx, iconY, iconSize, glyphCol)

            // 设备名：纯白加粗（卡片弹出时上移并略微缩小）
            val len = cell.name.length
            val fs = (when {
                len <= 3 -> 62f
                len == 4 -> 54f
                len <= 6 -> 46f
                else -> 38f
            }) * (1f - 0.12f * e)
            setText(dm(fs), 0xFFFFFFFF.toInt(), 0.02f, 2)
            val fm = textPaint.fontMetrics
            val nameCy = hcy - dm(34f) - dm(56f) * e
            drawCentered(canvas, cell.name, cx, nameCy - (fm.ascent + fm.descent) / 2f, dm(340f))

            // 收起态：状态胶囊 + 提示（卡片弹出时淡出）
            val fa = (1f - e * 1.7f).coerceIn(0f, 1f)
            if (fa > 0.01f) {
                val stText = when {
                    on -> "已打开"
                    cell.online -> "已关闭"
                    else -> "离线"
                }
                val stCol = when {
                    on -> cell.color
                    cell.online -> 0xFF9FB1C4.toInt()
                    else -> 0xFF7C8A9A.toInt()
                }
                setText(dm(28f), argb(fa, stCol), 0.03f, 1)
                val tw = textPaint.measureText(stText)
                val cw = tw + dm(54f)
                val ch = dm(46f)
                val cyC = hcy + dm(44f)
                homeRect.set(cx - cw / 2f, cyC - ch / 2f, cx + cw / 2f, cyC + ch / 2f)
                fill.style = Paint.Style.FILL
                fill.shader = null
                fill.color = if (on) argb(0.16f * fa, cell.color) else argb(0.05f * fa, 0xFFFFFFFF.toInt())
                canvas.drawRoundRect(homeRect, ch / 2f, ch / 2f, fill)
                stroke.style = Paint.Style.STROKE
                stroke.shader = null
                if (on) {
                    stroke.strokeWidth = dm(6f)
                    stroke.color = argb(0.14f * pulse * fa, cell.color)
                    canvas.drawRoundRect(homeRect, ch / 2f, ch / 2f, stroke)
                }
                stroke.strokeWidth = dm(1.6f)
                stroke.color = if (on) argb(0.62f * fa, cell.color) else argb(0.12f * fa, 0xFFFFFFFF.toInt())
                canvas.drawRoundRect(homeRect, ch / 2f, ch / 2f, stroke)
                fill.color = argb(fa, stCol)
                canvas.drawCircle(homeRect.left + dm(24f), cyC, dm(5f), fill)
                textPaint.textAlign = Paint.Align.LEFT
                val stFm = textPaint.fontMetrics
                canvas.drawText(stText, homeRect.left + dm(38f), cyC - (stFm.ascent + stFm.descent) / 2f, textPaint)
                textPaint.textAlign = Paint.Align.CENTER

            }

            // 快捷开关卡（停稳后弹出）
            if (homeCardAnim > 0.01f) {
                drawHomeCard(canvas, cell, st, now, on)
                val L = homeCardLayout(cell, st)
                val ha = ((homeCardAnim - 0.5f) * 2f).coerceIn(0f, 1f)
                if (ha > 0.01f) {
                    setText(dm(18f), argb(0.92f * ha, 0xFF8094AA.toInt()), 0.02f)
                    val hf = textPaint.fontMetrics
                    drawCentered(canvas, "轻触名称进入控制页", cx, L.y + L.h + dm(24f) - (hf.ascent + hf.descent) / 2f, dm(320f))
                }
            } else {
                homeKnobBusy = false
            }
        } else {
            val online = cells.count { it.online }
            val big = online.toString()
            val bigSize = when (big.length) {
                1, 2 -> dm(168f)
                3 -> dm(124f)
                else -> dm(90f)
            }
            setText(bigSize, C.TEXT, 0.01f, 3)
            val fm = textPaint.fontMetrics
            drawCentered(canvas, big, cx, hcy - dm(34f) - (fm.ascent + fm.descent) / 2f, dm(360f))
            setText(dm(34f), 0xFF9FB1C4.toInt(), 0.08f)
            val fm2 = textPaint.fontMetrics
            drawCentered(canvas, "在线 · 共 ${cells.size} 台", cx, hcy + dm(92f) - (fm2.ascent + fm2.descent) / 2f, dm(380f))
            setText(dm(23f), 0xFF6F7D8C.toInt(), 0.04f)
            drawCentered(canvas, "旋转圆环选择设备", cx, hcy + dm(146f), dm(300f))
        }

        // 4) 热区：卡片控件 > 卡片整块 > 环内空白取消选中；未选中时点中心进设备库
        if (collect) {
            if (pick == null) {
                out.add(Hit("homeCenter", cx, hcy, dm(168f), dm(168f)) { onHomeCenterTap() })
            } else {
                val cell = cells[pick]
                val cst = states[cell.id]
                val ckey = cell.key
                out.add(Hit("homeBg", cx, hcy, dm(262f), dm(262f)) { dismissHomePick() })
                val goDetail: () -> Unit = {
                    val cur = homePickedCell()
                    if (cur != null && cur.key == ckey) onHomeCellTap(cur)
                }
                if (homeCardAnim > 0.55f) {
                    val L = homeCardLayout(cell, cst)
                    out.add(Hit("homeCardBlank", L.x + L.w / 2f, L.y + L.h / 2f, L.w / 2f, L.h / 2f) { touchHomeCard() })
                    if (!cell.online) {
                        // 离线：只有卡片整块热区（点一下只重置计时）
                    } else if (isHomeCover(cell, cst)) {
                        val bh = dm(60f)
                        val bw = dm(150f)
                        val by = L.y + dm(34f)
                        out.add(Hit("homeCardOpen", L.x + dm(22f) + bw / 2f, by + bh / 2f, bw / 2f, bh / 2f) {
                            val cur = homePickedCell()
                            if (cur != null && cur.key == ckey) homeCoverAction(cur, true)
                        })
                        out.add(Hit("homeCardClose", L.x + L.w - dm(22f) - bw / 2f, by + bh / 2f, bw / 2f, bh / 2f) {
                            val cur = homePickedCell()
                            if (cur != null && cur.key == ckey) homeCoverAction(cur, false)
                        })
                    } else if (isHomeStatusCard(cell, cst)) {
                        out.add(Hit("homeCardView", L.x + L.w - dm(32f) - dm(51f), L.y + dm(33f) + dm(29f), dm(51f), dm(29f)) { goDetail() })
                    } else {
                        val rowC = if (L.h > dm(150f)) L.y + dm(56f) else L.y + dm(58f)
                        out.add(Hit("homeCardPower", cx, rowC, dm(156f), dm(44f)) {
                            val cur = homePickedCell()
                            if (cur != null && cur.key == ckey) toggleHomePower(cur)
                        })
                        if (homeCardHasSlider(cell, cst)) {
                            out.add(Hit("homeCardSlider", L.x + dm(62f) + dm(105f), L.y + dm(144f), dm(120f), dm(32f)) { touchHomeCard() })
                        } else if (isHomeClimate(cell, cst)) {
                            val cy2 = L.y + dm(144f)
                            out.add(Hit("homeCardMinus", L.x + dm(62f), cy2, dm(34f), dm(34f)) {
                                val cur = homePickedCell()
                                if (cur != null && cur.key == ckey) homeTempStep(cur, -1.0)
                            })
                            out.add(Hit("homeCardPlus", L.x + L.w - dm(62f), cy2, dm(34f), dm(34f)) {
                                val cur = homePickedCell()
                                if (cur != null && cur.key == ckey) homeTempStep(cur, 1.0)
                            })
                        }
                    }
                    // 卡片上方图标/名称：进完整控制
                    out.add(Hit("homeCardDetail", cx, hcy - dm(126f), dm(172f), dm(66f)) { goDetail() })
                } else if (homeCardTarget == 0) {
                    // 收起态：点图标/名称进控制页，点状态胶囊重新弹出开关卡
                    out.add(Hit("homeCardDetail", cx, hcy - dm(96f), dm(168f), dm(92f)) { goDetail() })
                    out.add(Hit("homeCardPill", cx, hcy + dm(44f), dm(132f), dm(31f)) {
                        val cur = homePickedCell()
                        if (cur != null && cur.key == ckey) {
                            val now2 = SystemClock.uptimeMillis()
                            homeCardAutoHidden = false
                            homeSettleAt = now2
                            homeLastAct = now2
                            invalidate()
                        }
                    })
                }
            }
        }

        // 选中态的呼吸/涟漪节拍（仅当前页对齐全屋且选中时运行）
        handler.removeCallbacks(homePulse)
        if (pick != null && page == 0 && pageIndex == 0 && offset == pageIndex.toFloat() &&
            animator == null && !standby) {
            handler.postDelayed(homePulse, if (homeCardBusy || homeKnobBusy) 16L else 60L)
        }
        stroke.strokeCap = Paint.Cap.ROUND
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
            drawLightsPanel(canvas, states, b, collect, out, b.lights)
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
                    action = {
                        if (st != null) toggleLight(st)
                        else listener?.onToast(if (b.lights.getOrNull(i) == null) "未绑定灯光" else "灯光暂不可用")
                    },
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

    /** 灯光列表卡片：灯光页（b.lights）和房间页（roomLightIds）共用。轻点行切换，长按调亮度。 */
    private fun drawLightsPanel(
        canvas: Canvas,
        states: Map<String, HassState>,
        b: EntityBindings,
        collect: Boolean,
        out: MutableList<Hit>,
        ids: List<String?>,
        prefix: String = "灯光",
        keyPrefix: String = "r"
    ) {
        val rows = ids.mapIndexedNotNull { i, id -> if (id == null) null else Triple(i, id, states[id]) }
        val onCount = rows.count { it.third?.state == "on" }
        val allOffline = rows.isNotEmpty() && rows.none { DeviceCatalog.available(it.third) }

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
        canvas.drawText(
            when {
                repo.connection.value.kind != ConnKind.CONNECTED -> "$prefix · 未连接"
                rows.isEmpty() -> "$prefix · 未绑定"
                allOffline -> if (prefix == "灯光") "灯光 · 离线" else "$prefix · 灯光离线"
                else -> "$prefix · $onCount 盏已开"
            },
            hx, headerBase, textPaint
        )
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
                val pressed = pressedKey == "$keyPrefix$slot"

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
                    out.add(Hit("$keyPrefix$slot", rowRect.centerX(), rowRect.centerY(), rowRect.width() / 2f, rowRect.height() / 2f) {
                        toggleLightEntity(id)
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
        toggleLightEntity(id)
    }

    /** 灯光页/房间页的灯可能是 light 实体，也可能是名称含「灯」的 switch 实体。 */
    private fun toggleLightEntity(id: String) {
        val st = repo.states.value[id] ?: return
        if (!DeviceCatalog.available(st)) return
        when (st.domain) {
            "light" -> toggleLight(st)
            "switch", "input_boolean" -> repo.callService(st.domain, if (st.state == "on") "turn_off" else "turn_on", id)
            else -> repo.callService(st.domain, if (st.state == "on") "turn_off" else "turn_on", id)
        }
    }

    // ------------------------------------------------------------- room

    /** 房间页的灯：优先用显式 roomLights；否则取四角里绑定的 light 实体或名称含「灯」的 switch。 */
    private fun roomLightIds(spec: DialPage): List<String> {
        val explicit = spec.roomLights.filter { it.contains('.') }.distinct()
        if (explicit.isNotEmpty()) return explicit
        return spec.slots.filterNotNull().filter { id ->
            val dom = id.substringBefore('.')
            dom == "light" || (dom == "switch" && isLightEntity(id, repo.states.value[id]))
        }.distinct()
    }

    private fun isLightEntity(id: String, st: HassState?): Boolean {
        val name = repo.bindings.value.aliases[id] ?: st?.friendlyName ?: ""
        return name.contains("灯") || id.contains("_light") || id.contains("_deng")
    }

    /** 房间页中央下方的环境读数：温度 / 湿度 / PM2.5（按绑定顺序），没有可用读数时返回空串。 */
    private fun roomEnvText(spec: DialPage, states: Map<String, HassState>): String {
        val parts = ArrayList<String>()
        for (id in spec.roomSensors) {
            val s = states[id] ?: continue
            if (!DeviceCatalog.available(s)) continue
            if (s.domain == "binary_sensor") {
                if (s.state == "on") parts.add(repo.bindings.value.name(id, s).take(8) + "告警")
                continue
            }
            val raw = s.state.toDoubleOrNull() ?: continue
            val unit = s.attrString("unit_of_measurement").orEmpty()
            val value = fmtNum(raw)
            parts.add(when {
                unit == "°C" || unit == "℃" -> "$value°"
                unit == "%" -> "$value%"
                unit.startsWith("µg") || unit.startsWith("μg") -> "PM2.5 $value"
                unit.isBlank() -> value
                else -> "$value$unit"
            })
        }
        return parts.joinToString(" · ")
    }

    private fun drawRoom(
        canvas: Canvas,
        states: Map<String, HassState>,
        b: EntityBindings,
        spec: DialPage,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        val connected = repo.connection.value.kind == ConnKind.CONNECTED
        val lightIds = roomLightIds(spec)
        val lights = lightIds.mapNotNull { states[it] }
        val availLights = lights.filter { DeviceCatalog.available(it) }
        val onLights = lights.filter { connected && it.state == "on" }

        if (lightsExpanded || lightsT > 0.001f) {
            drawLightsPanel(canvas, states, b, collect, out, lightIds, spec.title.ifBlank { "房间" }, "rp")
            return
        }

        drawHubBase(canvas)
        setText(dm(14f), C.TEXT2, 0.3f)
        drawCentered(canvas, "灯光", cx, cy - dm(56f), dm(220f))
        setText(dm(43f), C.TEXT, 0.02f, 3)
        drawCentered(
            canvas,
            when {
                !connected -> "未连接"
                lights.isEmpty() -> "未绑定"
                availLights.isEmpty() -> "灯光离线"
                else -> "${onLights.size} 盏已开"
            },
            cx, cy - dm(4f), dm(250f)
        )
        drawDivider(canvas, cy + dm(22f))
        val env = roomEnvText(spec, states)
        setText(dm(13f), 0xFF7F8F9F.toInt(), 0.04f)
        drawCentered(canvas, env.ifBlank { "点此展开灯光" }, cx, cy + dm(48f), dm(246f))
        setText(dm(11.6f), C.TEXT3, 0.08f)
        drawCentered(canvas, "轻点展开 · 四角直接控制", cx, cy + dm(76f), dm(220f))

        val xs = floatArrayOf(cx - dm(167.2f), cx + dm(167.2f), cx - dm(167.2f), cx + dm(167.2f))
        val ys = floatArrayOf(cy - dm(167.2f), cy - dm(167.2f), cy + dm(167.2f), cy + dm(167.2f))
        for (i in 0 until 4) {
            drawRoomCorner(canvas, "rm:$i", xs[i], ys[i], states, b, spec.slots.getOrNull(i), connected, collect, out)
        }
    }

    private fun drawRoomCorner(
        canvas: Canvas,
        key: String,
        x: Float,
        y: Float,
        states: Map<String, HassState>,
        b: EntityBindings,
        id: String?,
        connected: Boolean,
        collect: Boolean,
        out: MutableList<Hit>
    ) {
        if (id == null) {
            drawNode(
                canvas, key, x, y, C.GRAY, "＋", "未绑定", false, R.drawable.ic_home,
                action = { listener?.onOpenSettings() }, collect = collect, out = out
            )
            return
        }
        val st = states[id]
        val domain = id.substringBefore('.')
        val usable = connected && DeviceCatalog.available(st)
        val active = usable && DeviceCatalog.active(st)
        val name = b.name(id, st)

        if (domain == "sensor" || domain == "binary_sensor") {
            val value = when (domain) {
                "binary_sensor" -> if (st?.state == "on") "触发" else "正常"
                else -> sensorWithUnit(id, states, "")
            }
            val color = if (domain == "binary_sensor" && st?.state == "on") C.RED else 0xFF5FD68B.toInt()
            drawNode(canvas, key, x, y, color, name, "", false, null, info = true, value = value, collect = false, out = out)
            return
        }

        val lightLike = domain == "light" || (domain == "switch" && isLightEntity(id, st))
        val color = when {
            lightLike -> 0xFFFFB45C.toInt()
            domain == "climate" -> if (st?.state == "heat") C.ORANGE else 0xFF5CC8FF.toInt()
            domain == "cover" -> 0xFF9D8CFF.toInt()
            domain == "fan" -> 0xFF7CE7FF.toInt()
            domain == "humidifier" -> 0xFF6CC0FF.toInt()
            else -> C.GREEN
        }
        val glyph = when {
            lightLike -> R.drawable.ic_light
            domain == "climate" -> R.drawable.ic_ac
            domain == "cover" -> R.drawable.ic_curtain
            domain == "media_player" -> R.drawable.ic_speaker
            domain == "fan" -> R.drawable.ic_fan
            domain == "humidifier" -> R.drawable.ic_dry
            else -> R.drawable.ic_power
        }
        val status = when {
            !connected -> "未连接"
            st == null || !DeviceCatalog.available(st) -> "不可用"
            lightLike -> lightStatus(st)
            domain == "climate" -> if (st.state == "off") "已关" else modeName(st.state) + " " + targetTempText(st)
            domain == "cover" -> when (st.state) {
                "open" -> st.attrNumber("current_position")?.let { "开 ${it.roundToInt()}%" } ?: "已打开"
                "opening" -> "打开中"
                "closing" -> "关闭中"
                "closed" -> "已关闭"
                else -> DeviceCatalog.status(st)
            }
            domain == "media_player" -> mediaStatus(st)
            else -> DeviceCatalog.status(st)
        }
        drawNode(
            canvas, key, x, y, color, name, status, active, glyph,
            action = {
                val live = repo.states.value[id]
                if (live != null && repo.connection.value.kind == ConnKind.CONNECTED) toggleRoomEntity(live)
                else listener?.onToast("设备暂不可用")
            },
            collect = collect, out = out
        )
    }

    private fun toggleRoomEntity(st: HassState) {
        if (!DeviceCatalog.available(st)) {
            listener?.onToast("设备暂不可用")
            return
        }
        when (st.domain) {
            "light" -> toggleLight(st)
            "switch", "input_boolean", "fan", "humidifier" ->
                repo.callService(st.domain, if (st.state == "on") "turn_off" else "turn_on", st.entityId)
            "climate" -> repo.callService("climate", if (st.state == "off") "turn_on" else "turn_off", st.entityId)
            "cover" -> repo.callService("cover", if (st.state == "open" || st.state == "opening") "close_cover" else "open_cover", st.entityId)
            "media_player" -> repo.callService("media_player", "media_play_pause", st.entityId)
            else -> listener?.onToast("该设备暂不支持快捷开关")
        }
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

    // ------------------------------------------------------------- printer

    private fun printerAccent(p: PrinterInfo): Int = when {
        p.failed -> C.RED
        p.running -> C.ACCENT2
        p.paused -> 0xFFFFC76A.toInt()
        p.finished -> 0xFF6EF0B5.toInt()
        p.offline -> C.GRAY
        else -> 0xFF5E7A93.toInt()
    }

    /** 两色按 t 混合（含 alpha），用于进度段由暗到亮的渐变。 */
    private fun mixColor(a: Int, b: Int, t: Float): Int {
        val tt = t.coerceIn(0f, 1f)
        val aa = (a ushr 24) and 0xFF
        val ba = (b ushr 24) and 0xFF
        val ar = (a shr 16) and 0xFF
        val ag = (a shr 8) and 0xFF
        val ab = a and 0xFF
        val br = (b shr 16) and 0xFF
        val bg = (b shr 8) and 0xFF
        val bb = b and 0xFF
        val al = (aa + (ba - aa) * tt).toInt().coerceIn(0, 255)
        val r = (ar + (br - ar) * tt).toInt().coerceIn(0, 255)
        val g = (ag + (bg - ag) * tt).toInt().coerceIn(0, 255)
        val bl = (ab + (bb - ab) * tt).toInt().coerceIn(0, 255)
        return (al shl 24) or (r shl 16) or (g shl 8) or bl
    }

    private fun drawPrinter(canvas: Canvas, states: Map<String, HassState>, collect: Boolean, out: MutableList<Hit>) {
        handler.removeCallbacks(printerTick)
        val p = PrinterInfo.find(states)
        if (p == null) {
            drawHubBase(canvas)
            setText(dm(14f), C.TEXT2, 0.3f)
            drawCentered(canvas, "拓竹打印机", cx, cy - dm(58f), dm(240f))
            setText(dm(30f), C.TEXT, 0.02f, 1)
            drawCentered(canvas, "未发现打印机", cx, cy - dm(6f), dm(260f))
            setText(dm(16f), C.TEXT2, 0.04f)
            drawCentered(canvas, "在 Home Assistant 添加 Bambu Lab 集成后自动显示", cx, cy + dm(44f), dm(250f))
            return
        }
        val accent = printerAccent(p)
        val connected = repo.connection.value.kind == ConnKind.CONNECTED
        // 动效时钟（秒）：只在打印机页可见时由 printerTick 驱动
        val t = (SystemClock.uptimeMillis() % 100_000_000L) / 1000f

        // 顶部：型号与名称；右侧仓灯按钮
        setText(dm(17f), C.LABEL, 0.12f)
        drawCentered(canvas, "拓竹 ${p.model} · ${p.name}", cx, cy - dm(250f), dm(250f))
        if (p.lightEntity != null) {
            val lx = cx + dm(148f)
            val ly = cy - dm(256f)
            fill.style = Paint.Style.FILL
            if (p.lightOn) {
                fill.shader = RadialGradient(lx, ly, dm(32f), 0x40FFD58A, 0x00FFD58A, Shader.TileMode.CLAMP)
                canvas.drawCircle(lx, ly, dm(32f), fill)
            }
            fill.shader = null
            fill.color = if (p.lightOn) 0xFFFFD58A.toInt() else 0x4D93A5B8
            canvas.drawCircle(lx, ly, dm(8.5f), fill)
            fill.color = if (p.lightOn) 0xFFFFEBC6.toInt() else 0x338A9CAF
            canvas.drawRoundRect(RectF(lx - dm(4.4f), ly + dm(6.4f), lx + dm(4.4f), ly + dm(12.4f)), dm(2f), dm(2f), fill)
            if (p.lightOn) {
                stroke.shader = null
                stroke.style = Paint.Style.STROKE
                stroke.strokeCap = Paint.Cap.ROUND
                stroke.strokeWidth = dm(1.6f)
                stroke.color = 0x99FFD58A.toInt()
                for (i in 0 until 3) {
                    val a = Math.toRadians((-150 + i * 60).toDouble())
                    canvas.drawLine(
                        lx + dm(15f) * cos(a).toFloat(), ly + dm(15f) * sin(a).toFloat(),
                        lx + dm(21f) * cos(a).toFloat(), ly + dm(21f) * sin(a).toFloat(), stroke
                    )
                }
            }
            if (collect) out.add(Hit("printerLight", lx, ly, dm(34f), dm(34f)) {
                if (connected) repo.callService("light", "toggle", p.lightEntity)
            })
        }

        // 进度环（HUD 风格）：柔光底 → 外围细环与刻度针 → 60 段弧形栅格（不画端点指针）
        val rcY = cy - dm(18f)
        val R = dm(148f)
        val segRect = RectF(cx - R, rcY - R, cx + R, rcY + R)
        val sweepPct = 360f * p.progress.coerceIn(0, 100) / 100f
        // 1) 整段进度垫一层很淡的辉光，给分段环垫出体积，不抢主环
        if (p.progress > 0) {
            stroke.shader = null
            stroke.style = Paint.Style.STROKE
            stroke.strokeCap = Paint.Cap.ROUND
            stroke.strokeWidth = dm(24f)
            stroke.color = argb(0.10f, accent)
            canvas.drawArc(segRect, -90f, if (p.progress >= 100) 360f else sweepPct, false, stroke)
        }
        // 2) 外围细环 + 每 15° 一根刻度针（90° 方位更长更亮，进度经过的针被点亮）；正上方那根不画，免得像竖着的“1”
        val rOut = R + dm(16f)
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeCap = Paint.Cap.BUTT
        stroke.strokeWidth = dm(1.2f)
        stroke.color = 0x1FFFFFFF
        canvas.drawCircle(cx, rcY, rOut, stroke)
        for (i in 1 until 24) {
            val deg = i * 15f
            val a = Math.toRadians((deg - 90f).toDouble())
            val major = i % 6 == 0
            val r0 = rOut + dm(4f)
            val r1 = rOut + dm(if (major) 13f else 6.5f)
            val lit = p.progress > 0 && deg <= p.progress * 3.6f + 0.01f
            // 一圈缓慢流动的光波：每根针的亮度轻轻起伏（波长约 12 根针），不改变长度
            val wave = 0.5f + 0.5f * sin(t * 1.6f - i * 0.52f)
            stroke.strokeWidth = dm(if (major) 2f else 1.3f)
            stroke.color = when {
                lit -> argb((if (major) 0.85f else 0.55f) * (0.58f + 0.42f * wave), accent)
                major -> argb(0.38f * (0.35f + 0.65f * wave), 0xFFFFFFFF.toInt())
                else -> argb(0.20f * (0.28f + 0.72f * wave), 0xFFFFFFFF.toInt())
            }
            canvas.drawLine(
                cx + r0 * cos(a).toFloat(), rcY + r0 * sin(a).toFloat(),
                cx + r1 * cos(a).toFloat(), rcY + r1 * sin(a).toFloat(), stroke
            )
        }
        // 3) 主环：60 段弧形栅格，每段 6° 画 4.4°、留 1.6° 缝；越靠近端点越亮（轻微白化）
        val segs = 60
        val segDeg = 360f / segs
        val segSweep = segDeg - 1.6f
        val done = p.progress.coerceIn(0, 100) / 100f * segs
        // 已完成弧上的柔和流光：在完成段内来回（三角波），不越界
        val flowPos = if (done >= 1.5f) {
            val phase = (t / 3.6f) % 1f
            val tri = if (phase < 0.5f) phase * 2f else 2f - phase * 2f
            tri * done
        } else -10f
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeCap = Paint.Cap.BUTT
        stroke.strokeWidth = dm(11f)
        for (i in 0 until segs) {
            val start = -90f + i * segDeg
            val f = (done - i).coerceIn(0f, 1f)
            if (f <= 0f) {
                // 未完成段：轻微的流动暗波，像待点亮的格子
                val dim = 0.06f + 0.075f * (0.5f + 0.5f * sin(t * 1.2f - i * 0.32f))
                stroke.color = argb(dim, 0xFFFFFFFF.toInt())
                canvas.drawArc(segRect, start, segSweep, false, stroke)
            } else {
                val frac = (i + 0.5f) / segs
                var a = 0.58f + 0.42f * frac
                var wm = 0.20f * frac
                if (flowPos > -1f) {
                    val sd = abs(i + 0.5f - flowPos)
                    val se = (1f - sd / 3.2f).coerceAtLeast(0f).let { it * it }
                    if (se > 0.02f) {
                        a = min(1f, a + 0.35f * se)
                        wm = maxOf(wm, 0.65f * se)
                    }
                }
                stroke.color = argb(a, mixColor(accent, 0xFFFFFFFF.toInt(), wm))
                canvas.drawArc(segRect, start, segSweep * f, false, stroke)
            }
        }
        // 已完成：上半圈外散落彩屑（取料盘真实颜色）
        if (p.finished) {
            val palette = (p.trays.filter { !it.empty }.map { it.color } +
                listOf(accent, 0xFFFFD58A.toInt(), C.ACCENT2, 0xFFFF9AA8.toInt())).distinct()
            fill.shader = null
            fill.style = Paint.Style.FILL
            for (i in 0 until 16) {
                val a = Math.toRadians((-172f + i * 164f / 15f).toDouble())
                val rr = R + dm(26f + (i % 4) * 5f)
                fill.color = argb(0.85f, palette[i % palette.size])
                canvas.drawCircle(cx + rr * cos(a).toFloat(), rcY + rr * sin(a).toFloat(), dm(2.4f + (i % 3) * 1.1f), fill)
            }
        }

        // 环内：状态 / 大号百分比（数字与 % 分开排版，% 上标提亮）/ 层数与速度
        setText(dm(21f), if (p.offline) C.GRAY else accent, 0.16f, 1)
        drawCentered(canvas, if (p.offline) "离线" else p.statusText, cx, rcY - dm(46f), dm(250f))
        if (p.idle || p.offline) {
            setText(dm(66f), C.TEXT3, 0f, 3)
            drawCentered(canvas, "—", cx, rcY + dm(30f), dm(240f))
        } else {
            val num = p.progress.toString()
            val numSize = dm(104f)
            val numColor = when {
                p.failed -> C.RED
                p.finished -> accent
                else -> C.TEXT
            }
            setText(numSize, numColor, 0f, 3)
            val nw = textPaint.measureText(num)
            setText(dm(38f), argb(0.85f, accent), 0f, 1)
            val pw = textPaint.measureText("%")
            val gap = dm(3f)
            val total = nw + gap + pw
            val left = cx - total / 2f
            val baseY = rcY + dm(38f)
            setText(numSize, numColor, 0f, 3)
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(num, left, baseY, textPaint)
            setText(dm(38f), argb(0.85f, accent), 0f, 1)
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText("%", left + nw + gap, baseY - dm(40f), textPaint)
            textPaint.textAlign = Paint.Align.CENTER
        }
        // 数字上方两侧的 HUD 角弧，收束"仪表"的视觉框
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeWidth = dm(2.2f)
        stroke.color = argb(if (p.offline) 0.16f else 0.28f + 0.12f * (0.5f + 0.5f * sin(t * 1.6f)), accent)
        val br = dm(132f)
        val brRect = RectF(cx - br, rcY - br, cx + br, rcY + br)
        canvas.drawArc(brRect, -66f, 30f, false, stroke)
        canvas.drawArc(brRect, -144f, 30f, false, stroke)
        val sub = listOfNotNull(
            p.layer.takeIf { !p.idle && !p.offline },
            p.speed.takeIf { p.running || p.paused }
        ).joinToString(" · ")
        if (sub.isNotEmpty()) {
            setText(dm(19f), C.TEXT2, 0.05f)
            drawCentered(canvas, sub, cx, rcY + dm(84f), dm(280f))
        }

        // 任务名（空闲显示提示）
        val taskLine = when {
            p.offline -> "打印机离线"
            p.task != null -> p.task
            p.finished -> "已完成"
            p.failed -> "打印失败"
            else -> "等待打印任务"
        }
        setText(dm(20f), if (p.task != null && !p.offline) C.TEXT else C.TEXT3, 0.02f)
        drawCentered(canvas, taskLine, cx, cy + dm(190f), dm(310f))

        // 温度三列：喷嘴 / 热床 / 仓温，加热中橙色、到位青色
        val cols = listOf(
            Triple("喷嘴", p.nozzle, cx - dm(112f)),
            Triple("热床", p.bed, cx),
            Triple("仓温", p.chamber, cx + dm(112f))
        )
        for ((label, t, tx) in cols) {
            setText(dm(14.5f), C.LABEL, 0.12f)
            drawCentered(canvas, label, tx, cy + dm(226f), dm(120f))
            val vc = when {
                !t.heating -> C.TEXT2
                t.current != null && t.current >= (t.target ?: 0.0) - 3.0 -> C.ACCENT2
                else -> C.ORANGE
            }
            setText(dm(23f), vc, 0.01f, 1)
            drawCentered(canvas, t.text(), tx, cy + dm(258f), dm(120f))
        }

        // 底部：AMS 料盘色点 + 剩余时间/用量/湿度
        val note = when {
            p.offline -> null
            p.finished -> p.weight?.let { "用量 $it" } ?: p.elapsed?.let { "用时 $it" } ?: "已完成"
            p.failed -> if (p.errorCount > 0) "错误 ${p.errorCount} 项" else "打印失败"
            p.running || p.paused -> p.remaining ?: p.elapsed?.let { "已用 $it" }
            else -> p.amsHumidity?.let { "AMS 湿度 $it%" }
        }
        val sr = dm(10.5f)
        val sgap = dm(8f)
        val spoolW = if (p.trays.isEmpty()) 0f else p.trays.size * sr * 2 + (p.trays.size - 1) * sgap
        setText(dm(18f), if (p.failed) C.RED else C.TEXT2, 0.03f)
        val noteW = if (note != null) textPaint.measureText(note) else 0f
        val between = if (p.trays.isNotEmpty() && note != null) dm(16f) else 0f
        var x = cx - (spoolW + between + noteW) / 2f
        val rowY = cy + dm(292f)
        for (t in p.trays) {
            val tx = x + sr
            if (t.active) {
                fill.shader = RadialGradient(tx, rowY, dm(25f), argb(0.40f, t.color), argb(0f, t.color), Shader.TileMode.CLAMP)
                fill.style = Paint.Style.FILL
                canvas.drawCircle(tx, rowY, dm(25f), fill)
                fill.shader = null
            }
            if (t.empty) {
                stroke.shader = null
                stroke.style = Paint.Style.STROKE
                stroke.strokeCap = Paint.Cap.ROUND
                stroke.strokeWidth = dm(1.6f)
                stroke.color = 0x3DFFFFFF
                canvas.drawCircle(tx, rowY, sr - dm(1.2f), stroke)
            } else {
                fill.shader = null
                fill.style = Paint.Style.FILL
                fill.color = t.color
                canvas.drawCircle(tx, rowY, sr, fill)
                stroke.shader = null
                stroke.style = Paint.Style.STROKE
                stroke.strokeWidth = if (t.active) dm(2.2f) else dm(1.4f)
                // 深色/黑色耗材在深色背景上也要看得见，非空盘统一描一圈浅色边
                stroke.color = if (t.active) 0xFFFFFFFF.toInt() else 0x66FFFFFF
                canvas.drawCircle(tx, rowY, if (t.active) sr + dm(3.4f) else sr, stroke)
            }
            x += sr * 2 + sgap
        }
        if (note != null) {
            setText(dm(18f), if (p.failed) C.RED else C.TEXT2, 0.03f)
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(note, x + between, rowY + dm(6f), textPaint)
            textPaint.textAlign = Paint.Align.CENTER
        }

        // 打印页动效（刻度流光、进度流光）约 30fps；离开本页后下一拍自然停止
        handler.postDelayed(printerTick, 33L)
    }

    // ------------------------------------------------------------- vacuum

    private fun vacuumAccent(v: VacuumInfo): Int = when {
        v.warningCritical || v.state == "error" -> C.RED
        v.paused -> 0xFFFFC76A.toInt()
        v.cleaning || v.returning || v.dockBusy -> C.ACCENT2
        v.charging -> 0xFF6EF0B5.toInt()
        v.offline -> C.GRAY
        else -> 0xFF5E7A93.toInt()
    }

    /** 右上角电量条：电池图标 + 百分比，充电时电量填充变绿。 */
    private fun drawVacuumBattery(canvas: Canvas, x: Float, y: Float, pct: Int?, charging: Boolean, offline: Boolean) {
        val w = dm(74f)
        val h = dm(27f)
        val rect = RectF(x - w / 2f, y - h / 2f, x + w / 2f, y + h / 2f)
        fill.shader = null
        fill.style = Paint.Style.FILL
        fill.color = 0x0DFFFFFF
        canvas.drawRoundRect(rect, h / 2f, h / 2f, fill)
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.color = 0x1FFFFFFF
        stroke.strokeWidth = dm(1f)
        canvas.drawRoundRect(rect, h / 2f, h / 2f, stroke)

        val bw = dm(19f)
        val bh = dm(10f)
        val bx = rect.left + dm(9f)
        val by = y - bh / 2f
        val ink = if (offline) C.GRAY else 0xFFB9C6D4.toInt()
        stroke.strokeWidth = dm(1.4f)
        stroke.color = ink
        canvas.drawRoundRect(RectF(bx, by, bx + bw, by + bh), dm(2.2f), dm(2.2f), stroke)
        fill.color = ink
        canvas.drawRoundRect(RectF(bx + bw, y - dm(2.4f), bx + bw + dm(1.8f), y + dm(2.4f)), dm(0.9f), dm(0.9f), fill)

        val p = pct?.coerceIn(0, 100)
        if (p != null && p > 0) {
            fill.color = when {
                offline -> C.GRAY
                p <= 15 -> C.RED
                charging -> 0xFF6EF0B5.toInt()
                else -> C.ACCENT2
            }
            val inner = RectF(bx + dm(2f), by + dm(2f), bx + dm(2f) + (bw - dm(4f)) * p / 100f, by + bh - dm(2f))
            if (inner.width() > dm(0.5f)) canvas.drawRoundRect(inner, dm(1f), dm(1f), fill)
        }
        setText(dm(14.5f), if (offline) C.GRAY else C.TEXT2, 0f, 1)
        textPaint.textAlign = Paint.Align.LEFT
        val fm = textPaint.fontMetrics
        canvas.drawText(if (p == null) "—" else "$p%", bx + bw + dm(6f), y - (fm.ascent + fm.descent) / 2f, textPaint)
        textPaint.textAlign = Paint.Align.CENTER
    }

    /** 扫地机页的紧凑圆钮：图标在上、文字在下，半径 37 不挡进度环。 */
    private fun drawVacBtn(
        canvas: Canvas, key: String, x: Float, y: Float, color: Int, label: String,
        iconRes: Int? = null, glyph: String? = null, active: Boolean = false, enabled: Boolean = true,
        collect: Boolean, out: MutableList<Hit>, action: () -> Unit
    ) {
        val radius = dm(37f)
        val rr = if (pressedKey == key) radius * 0.94f else radius
        fill.style = Paint.Style.FILL
        fill.shader = null
        if (active && enabled) {
            fill.shader = RadialGradient(
                x, y, rr * 1.55f,
                intArrayOf(argb(0.26f, color), argb(0.07f, color), 0x00000000),
                floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawCircle(x, y, rr * 1.55f, fill)
            fill.shader = null
        }
        fill.color = if (active && enabled) argb(0.15f, color) else 0x0DFFFFFF
        canvas.drawCircle(x, y, rr, fill)
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeWidth = dm(1.3f)
        stroke.color = when {
            !enabled -> 0x12FFFFFF
            active -> argb(0.82f, color)
            else -> 0x1FFFFFFF
        }
        canvas.drawCircle(x, y, rr, stroke)

        val fg = when {
            !enabled -> 0x7AFFFFFF
            active -> mixColor(color, 0xFFFFFFFF.toInt(), 0.25f)
            else -> 0xFFC3D0DD.toInt()
        }
        val glyphY = y - dm(10f)
        if (iconRes != null) {
            val d = icon(iconRes)
            if (d != null) {
                DrawableCompat.setTint(d, fg)
                val isz = dm(26f).roundToInt()
                val top = (glyphY - isz / 2f).roundToInt()
                d.setBounds((x - isz / 2f).roundToInt(), top, (x + isz / 2f).roundToInt(), top + isz)
                d.draw(canvas)
            }
        } else if (glyph == "locate") {
            // 找机：准星
            stroke.shader = null
            stroke.style = Paint.Style.STROKE
            stroke.strokeCap = Paint.Cap.ROUND
            stroke.strokeWidth = dm(1.9f)
            stroke.color = fg
            canvas.drawCircle(x, glyphY, dm(7.6f), stroke)
            val a0 = dm(11.2f)
            val a1 = dm(13.2f)
            canvas.drawLine(x - a1, glyphY, x - a0, glyphY, stroke)
            canvas.drawLine(x + a0, glyphY, x + a1, glyphY, stroke)
            canvas.drawLine(x, glyphY - a1, x, glyphY - a0, stroke)
            canvas.drawLine(x, glyphY + a0, x, glyphY + a1, stroke)
            fill.shader = null
            fill.style = Paint.Style.FILL
            fill.color = fg
            canvas.drawCircle(x, glyphY, dm(2.1f), fill)
        }
        setText(dm(if (label.length > 3) 10.8f else 12.2f), fg, 0.02f, 1)
        drawCentered(canvas, label, x, y + dm(23f), rr * 1.7f)

        if (collect && enabled) out.add(Hit(key, x, y, radius * 1.2f, radius * 1.2f, action))
    }

    /**
     * 停靠/充电时的中央电量仪表：电池轮廓 + 5 格电量 + 大号百分比。
     * 与清扫/打印的 HUD 分段进度环区分开——这里是「电池剩多少」，不是「任务完成多少」。
     */
    private fun drawVacBatteryGauge(canvas: Canvas, v: VacuumInfo, rcY: Float, accent: Int, t: Float) {
        val offline = v.offline
        val pct = v.battery?.coerceIn(0, 100)
        val charging = v.charging && !offline
        val low = pct != null && pct <= 15 && !charging
        val tint = when {
            offline -> C.GRAY
            low -> C.RED
            charging -> 0xFF6EF0B5.toInt()
            else -> C.ACCENT2
        }

        // 顶部状态：充电中 / 已回坞 / 已充满
        setText(dm(21f), if (offline) C.GRAY else accent, 0.16f, 1)
        drawCentered(canvas, v.statusText, cx, rcY - dm(98f), dm(200f))

        // 电池外壳：横向电池轮廓 + 右侧正极凸点
        val bw = dm(180f)
        val bh = dm(90f)
        val nubW = dm(11f)
        val nubH = dm(36f)
        val gapN = dm(8f)
        val totalW = bw + gapN + nubW
        val left = cx - totalW / 2f
        val bodyCy = rcY - dm(10f)
        val body = RectF(left, bodyCy - bh / 2f, left + bw, bodyCy + bh / 2f)

        // 充电时外圈一层呼吸辉光
        val pulse = if (charging) 0.5f + 0.5f * sin(t * 2.2f) else 0f
        fill.shader = null
        fill.style = Paint.Style.FILL
        if (charging) {
            fill.color = argb(0.05f + 0.07f * pulse, tint)
            canvas.drawRoundRect(
                RectF(body.left - dm(10f), body.top - dm(10f), body.right + dm(10f), body.bottom + dm(10f)),
                dm(28f), dm(28f), fill
            )
        }
        // 壳内底色 + 轮廓
        fill.color = argb(0.06f, tint)
        canvas.drawRoundRect(body, dm(18f), dm(18f), fill)
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeWidth = dm(4.5f)
        stroke.color = argb(if (offline) 0.55f else 0.92f, tint)
        canvas.drawRoundRect(body, dm(18f), dm(18f), stroke)
        // 正极凸点
        fill.style = Paint.Style.FILL
        fill.color = argb(if (offline) 0.55f else 0.92f, tint)
        canvas.drawRoundRect(
            RectF(left + bw + gapN, bodyCy - nubH / 2f, left + totalW, bodyCy + nubH / 2f),
            dm(4f), dm(4f), fill
        )

        // 内部 5 格电量格：按百分比逐格点亮，未点亮格只留淡底
        val pad = dm(10f)
        val innerLeft = body.left + pad
        val innerRight = body.right - pad
        val innerTop = body.top + pad
        val innerBottom = body.bottom - pad
        val cells = 5
        val cellGap = dm(6f)
        val cellW = (innerRight - innerLeft - cellGap * (cells - 1)) / cells
        val cellR = dm(5f)
        val level = if (offline || pct == null) 0f else pct / 100f
        for (i in 0 until cells) {
            val x0 = innerLeft + i * (cellW + cellGap)
            val cellRect = RectF(x0, innerTop, x0 + cellW, innerBottom)
            fill.style = Paint.Style.FILL
            fill.color = argb(0.10f, 0xFFFFFFFF.toInt())
            canvas.drawRoundRect(cellRect, cellR, cellR, fill)
            val f = (level * cells - i).coerceIn(0f, 1f)
            if (f > 0f) {
                fill.color = when {
                    offline -> argb(0.5f, C.GRAY)
                    charging -> argb(0.80f + 0.20f * pulse, tint)
                    else -> argb(0.9f, tint)
                }
                val fw = cellW * f
                val r = min(cellR, fw / 2f)
                canvas.drawRoundRect(RectF(x0, innerTop, x0 + fw, innerBottom), r, r, fill)
            }
        }

        // 电池下方大号百分比
        val baseY = rcY + dm(100f)
        if (offline || pct == null) {
            setText(dm(66f), C.TEXT3, 0f, 3)
            drawCentered(canvas, "—", cx, baseY, dm(220f))
        } else {
            val num = pct.toString()
            val numColor = when {
                low -> C.RED
                charging -> 0xFF6EF0B5.toInt()
                else -> C.TEXT
            }
            setText(dm(72f), numColor, 0f, 3)
            val nw = textPaint.measureText(num)
            setText(dm(28f), argb(0.85f, tint), 0f, 1)
            val pw = textPaint.measureText("%")
            val gap = dm(3f)
            val leftT = cx - (nw + gap + pw) / 2f
            setText(dm(72f), numColor, 0f, 3)
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(num, leftT, baseY, textPaint)
            setText(dm(28f), argb(0.85f, tint), 0f, 1)
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText("%", leftT + nw + gap, baseY - dm(28f), textPaint)
            textPaint.textAlign = Paint.Align.CENTER
        }

        // 底部说明（充电状态已在顶部显示，这里只标「电量」）
        if (!offline) {
            setText(dm(19f), C.TEXT2, 0.05f)
            drawCentered(canvas, "电量", cx, rcY + dm(132f), dm(226f))
        }
    }

    private fun drawVacuum(canvas: Canvas, states: Map<String, HassState>, collect: Boolean, out: MutableList<Hit>) {
        handler.removeCallbacks(printerTick)
        val v = VacuumInfo.find(states)
        if (v == null) {
            drawHubBase(canvas)
            setText(dm(14f), C.TEXT2, 0.3f)
            drawCentered(canvas, "扫地机器人", cx, cy - dm(58f), dm(240f))
            setText(dm(30f), C.TEXT, 0.02f, 1)
            drawCentered(canvas, "未发现扫地机", cx, cy - dm(6f), dm(260f))
            setText(dm(16f), C.TEXT2, 0.04f)
            drawCentered(canvas, "在 Home Assistant 添加扫地机集成后自动显示", cx, cy + dm(44f), dm(250f))
            return
        }
        val accent = vacuumAccent(v)
        val connected = repo.connection.value.kind == ConnKind.CONNECTED
        val can = connected && !v.offline
        // 动效时钟（秒）：只在扫地机页可见时由 printerTick 驱动
        val t = (SystemClock.uptimeMillis() % 100_000_000L) / 1000f

        val pageCollect = collect && !vacProgramsOpen

        // 顶部：左上「一键」程序入口；名称；右上角电量
        drawVacPill(
            canvas, cx - dm(147f), cy - dm(250f), "一键",
            enabled = can && v.programs.isNotEmpty(), active = vacProgramsOpen,
            collect = pageCollect, out = out
        ) {
            vacProgramsOpen = true
            vacProgramsPage = 0
            invalidate()
        }
        setText(dm(17f), C.LABEL, 0.10f)
        drawCentered(canvas, "${v.name} · 扫地机", cx, cy - dm(250f), dm(182f))
        drawVacuumBattery(canvas, cx + dm(142f), cy - dm(250f), v.battery, v.charging, v.offline)

        // 四角动作：清扫/暂停、回坞、找机、风机档位
        val bxL = cx - dm(168f)
        val bxR = cx + dm(168f)
        val byT = cy - dm(164f)
        val byB = cy + dm(166f)
        val startLabel = when { v.paused -> "继续"; v.cleaning -> "暂停"; else -> "清扫" }
        val startColor = if (v.paused) 0xFFFFC76A.toInt() else C.ACCENT2
        drawVacBtn(
            canvas, "vacStart", bxL, byT, startColor, startLabel,
            iconRes = if (v.cleaning) R.drawable.ic_pause else R.drawable.ic_play,
            active = v.cleaning || v.paused, enabled = can, collect = pageCollect, out = out
        ) {
            when {
                v.cleaning -> repo.callService("vacuum", "pause", v.entityId)
                else -> repo.callService("vacuum", "start", v.entityId)
            }
        }
        val docked = v.state == "docked" || v.state == "idle"
        drawVacBtn(
            canvas, "vacDock", bxR, byT, C.ACCENT, "回坞",
            iconRes = R.drawable.ic_home, active = v.returning, enabled = can && !docked,
            collect = pageCollect, out = out
        ) {
            repo.callService("vacuum", "return_to_base", v.entityId)
        }
        drawVacBtn(
            canvas, "vacLocate", bxL, byB, C.ACCENT, "找机",
            glyph = "locate", active = false, enabled = can, collect = pageCollect, out = out
        ) {
            repo.callService("vacuum", "locate", v.entityId)
        }
        drawVacBtn(
            canvas, "vacFan", bxR, byB, C.ACCENT, "档位 ${v.fan}",
            iconRes = R.drawable.ic_fan, active = false, enabled = can && v.fanList.size > 1,
            collect = pageCollect, out = out
        ) {
            val i = v.fanList.indexOfFirst { it.equals(v.fanRaw, true) }
            val next = v.fanList[(i + 1) % v.fanList.size]
            repo.callService("vacuum", "set_fan_speed", v.entityId, mapOf("fan_speed" to next))
        }

        // 中央区域：清扫进度用 HUD 分段环；停靠/充电显示电池电量格；地图模式显示地图（点中央切换）
        val rcY = cy - dm(18f)
        val R = dm(142f)
        val showMap = vacMapMode && v.mapEntity != null
        if (showMap) {
            drawVacMap(canvas, v, states, rcY, R, accent, t)
        } else if (!v.showProgress) {
            drawVacBatteryGauge(canvas, v, rcY, accent, t)
        } else {
        val segRect = RectF(cx - R, rcY - R, cx + R, rcY + R)
        val value = v.gauge.coerceIn(0, 100)
        val showValue = !v.offline && (v.showProgress || v.battery != null)
        val sweepPct = 360f * value / 100f
        // 1) 整段进度垫一层很淡的辉光
        if (showValue && value > 0) {
            stroke.shader = null
            stroke.style = Paint.Style.STROKE
            stroke.strokeCap = Paint.Cap.ROUND
            stroke.strokeWidth = dm(24f)
            stroke.color = argb(0.10f, accent)
            canvas.drawArc(segRect, -90f, if (value >= 100) 360f else sweepPct, false, stroke)
        }
        // 2) 外围细环 + 每 15° 一根刻度针（90° 方位更长更亮，经过的针点亮，整圈流动光波）；正上方那根不画，免得像竖着的“1”
        val rOut = R + dm(16f)
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeCap = Paint.Cap.BUTT
        stroke.strokeWidth = dm(1.2f)
        stroke.color = 0x1FFFFFFF
        canvas.drawCircle(cx, rcY, rOut, stroke)
        for (i in 1 until 24) {
            val deg = i * 15f
            val a = Math.toRadians((deg - 90f).toDouble())
            val major = i % 6 == 0
            val r0 = rOut + dm(4f)
            val r1 = rOut + dm(if (major) 13f else 6.5f)
            val lit = showValue && value > 0 && deg <= value * 3.6f + 0.01f
            val wave = 0.5f + 0.5f * sin(t * 1.6f - i * 0.52f)
            stroke.strokeWidth = dm(if (major) 2f else 1.3f)
            stroke.color = when {
                lit -> argb((if (major) 0.85f else 0.55f) * (0.58f + 0.42f * wave), accent)
                major -> argb(0.38f * (0.35f + 0.65f * wave), 0xFFFFFFFF.toInt())
                else -> argb(0.20f * (0.28f + 0.72f * wave), 0xFFFFFFFF.toInt())
            }
            canvas.drawLine(
                cx + r0 * cos(a).toFloat(), rcY + r0 * sin(a).toFloat(),
                cx + r1 * cos(a).toFloat(), rcY + r1 * sin(a).toFloat(), stroke
            )
        }
        // 3) 主环：60 段弧形栅格，每段 6° 画 4.4°、留 1.6° 缝；越靠近端点越亮
        val segs = 60
        val segDeg = 360f / segs
        val segSweep = segDeg - 1.6f
        val done = value.coerceIn(0, 100) / 100f * segs
        val flowPos = if (showValue && done >= 1.5f) {
            val phase = (t / 3.6f) % 1f
            val tri = if (phase < 0.5f) phase * 2f else 2f - phase * 2f
            tri * done
        } else -10f
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeCap = Paint.Cap.BUTT
        stroke.strokeWidth = dm(11f)
        for (i in 0 until segs) {
            val start = -90f + i * segDeg
            val f = (done - i).coerceIn(0f, 1f)
            if (f <= 0f) {
                val dim = 0.06f + 0.075f * (0.5f + 0.5f * sin(t * 1.2f - i * 0.32f))
                stroke.color = argb(dim, 0xFFFFFFFF.toInt())
                canvas.drawArc(segRect, start, segSweep, false, stroke)
            } else {
                val frac = (i + 0.5f) / segs
                var a = 0.58f + 0.42f * frac
                var wm = 0.20f * frac
                if (flowPos > -1f) {
                    val sd = abs(i + 0.5f - flowPos)
                    val se = (1f - sd / 3.2f).coerceAtLeast(0f).let { it * it }
                    if (se > 0.02f) {
                        a = min(1f, a + 0.35f * se)
                        wm = maxOf(wm, 0.65f * se)
                    }
                }
                stroke.color = argb(a, mixColor(accent, 0xFFFFFFFF.toInt(), wm))
                canvas.drawArc(segRect, start, segSweep * f, false, stroke)
            }
        }
        // 环内：状态 / 大号数值（进度或电量）/ 房间与档位
        setText(dm(21f), if (v.offline) C.GRAY else accent, 0.16f, 1)
        drawCentered(canvas, v.statusText, cx, rcY - dm(44f), dm(200f))
        if (!showValue) {
            setText(dm(66f), C.TEXT3, 0f, 3)
            drawCentered(canvas, "—", cx, rcY + dm(30f), dm(220f))
        } else {
            val num = value.toString()
            val numSize = dm(100f)
            val numColor = when {
                v.warningCritical -> C.RED
                v.charging -> 0xFF6EF0B5.toInt()
                else -> C.TEXT
            }
            setText(numSize, numColor, 0f, 3)
            val nw = textPaint.measureText(num)
            setText(dm(36f), argb(0.85f, accent), 0f, 1)
            val pw = textPaint.measureText("%")
            val gap = dm(3f)
            val total = nw + gap + pw
            val left = cx - total / 2f
            val baseY = rcY + dm(36f)
            setText(numSize, numColor, 0f, 3)
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(num, left, baseY, textPaint)
            setText(dm(36f), argb(0.85f, accent), 0f, 1)
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText("%", left + nw + gap, baseY - dm(38f), textPaint)
            textPaint.textAlign = Paint.Align.CENTER
        }
        // 数值上方两侧的 HUD 角弧，随光波轻呼吸
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeWidth = dm(2.2f)
        stroke.color = argb(if (v.offline) 0.16f else 0.28f + 0.12f * (0.5f + 0.5f * sin(t * 1.6f)), accent)
        val br = dm(126f)
        val brRect = RectF(cx - br, rcY - br, cx + br, rcY + br)
        canvas.drawArc(brRect, -66f, 30f, false, stroke)
        canvas.drawArc(brRect, -144f, 30f, false, stroke)
        val sub = when {
            v.offline -> ""
            v.showProgress -> listOfNotNull(v.room, v.fan.takeIf { it != "—" }?.let { "${it}档" }).joinToString(" · ")
            else -> "电量"
        }
        if (sub.isNotEmpty()) {
            setText(dm(19f), C.TEXT2, 0.05f)
            drawCentered(canvas, sub, cx, rcY + dm(82f), dm(226f))
        }

        }
        if (v.mapEntity != null) {
            val hint = when {
                showMap -> "轻点地图切回仪表"
                !v.showProgress -> "轻点电池切换地图"
                else -> "轻点圆环切换地图"
            }
            setText(dm(12.5f), C.TEXT3, 0.08f)
            drawCentered(canvas, hint, cx, cy + dm(156f), dm(200f))
        }
        if (pageCollect && v.mapEntity != null) {
            out.add(Hit("vacMapToggle", cx, rcY, dm(102f), dm(102f)) {
                vacMapMode = !vacMapMode
                invalidate()
            })
        }

        // 模式 / 告警行
        val lineA = when {
            v.offline -> "扫地机离线"
            v.warning != null -> v.warning
            v.modeText != null -> v.modeText
            else -> v.statusText
        }
        // 清水箱缺水 / 污水箱已满会直接导致无法洗拖布，按严重告警显示红色
        val waterAlarm = v.warning != null &&
            (v.warning.startsWith("清水箱缺水") || v.warning.startsWith("污水箱已满"))
        setText(dm(18.5f), when {
            v.offline -> C.TEXT3
            v.warning != null -> if (v.warningCritical || waterAlarm) C.RED else C.ORANGE
            else -> C.TEXT2
        }, 0.02f)
        drawCentered(canvas, lineA, cx, cy + dm(190f), dm(230f))

        // 三列：房间 / 面积 / 用时
        val cols = listOf(
            Triple("房间", if (v.offline) "—" else v.room ?: "—", cx - dm(110f)),
            Triple("面积", if (v.offline) "—" else v.area ?: "—", cx),
            Triple("用时", if (v.offline) "—" else v.cleanTime ?: "—", cx + dm(110f))
        )
        for ((label, text, tx) in cols) {
            setText(dm(14.5f), C.LABEL, 0.12f)
            drawCentered(canvas, label, tx, cy + dm(226f), dm(115f))
            setText(dm(22f), C.TEXT2, 0.01f, 1)
            drawCentered(canvas, text, tx, cy + dm(258f), dm(115f))
        }

        // 底部：基座水箱状态 + 耗材提醒
        val note = if (v.offline) null else v.consumable
        if (!v.offline && (v.tanks.isNotEmpty() || note != null)) {
            val rowY = cy + dm(292f)
            val dot = dm(9.6f)
            val tgap = dm(7f)
            val itemGap = dm(15f)
            setText(dm(15.5f), C.TEXT2, 0.02f, 1)
            val labelWs = v.tanks.map { textPaint.measureText(it.label) }
            var tanksW = 0f
            v.tanks.indices.forEach { i ->
                tanksW += dot * 2 + tgap + labelWs[i]
                if (i > 0) tanksW += itemGap
            }
            setText(dm(17.5f), C.ORANGE, 0.03f)
            val noteW = if (note != null) textPaint.measureText(note) else 0f
            val between = if (v.tanks.isNotEmpty() && note != null) dm(18f) else 0f
            var x = cx - (tanksW + between + noteW) / 2f
            for (i in v.tanks.indices) {
                val tk = v.tanks[i]
                fill.shader = null
                fill.style = Paint.Style.FILL
                if (tk.on) {
                    fill.color = if (waterAlarm && tk.label == "清水") C.RED else tk.color
                    canvas.drawCircle(x + dot, rowY - dm(1f), dot, fill)
                } else {
                    stroke.shader = null
                    stroke.style = Paint.Style.STROKE
                    stroke.strokeWidth = dm(1.5f)
                    stroke.color = 0x4DFFFFFF
                    canvas.drawCircle(x + dot, rowY - dm(1f), dot - dm(1.2f), stroke)
                }
                setText(dm(15.5f), if (tk.on) { if (waterAlarm && tk.label == "清水") C.RED else tk.color } else C.TEXT3, 0.02f, 1)
                textPaint.textAlign = Paint.Align.LEFT
                canvas.drawText(tk.label, x + dot * 2 + tgap, rowY + dm(4f), textPaint)
                textPaint.textAlign = Paint.Align.CENTER
                x += dot * 2 + tgap + labelWs[i] + itemGap
            }
            if (note != null) {
                setText(dm(17.5f), C.ORANGE, 0.03f)
                textPaint.textAlign = Paint.Align.LEFT
                canvas.drawText(note, x - itemGap + between, rowY + dm(4f), textPaint)
                textPaint.textAlign = Paint.Align.CENTER
            }
        }

        if (vacProgramsOpen && page == 8) drawVacPrograms(canvas, v, accent, collect, out)

        // 扫地机页动效（刻度光波、进度流光）约 30fps；离开本页后下一拍自然停止
        handler.postDelayed(printerTick, 33L)
    }

    /** 顶部小胶囊入口（一键程序）。 */
    private fun drawVacPill(
        canvas: Canvas, x: Float, y: Float, label: String,
        enabled: Boolean, active: Boolean, collect: Boolean, out: MutableList<Hit>,
        action: () -> Unit
    ) {
        val w = dm(58f)
        val h = dm(27f)
        val rect = RectF(x - w / 2f, y - h / 2f, x + w / 2f, y + h / 2f)
        fill.shader = null
        fill.style = Paint.Style.FILL
        fill.color = if (active && enabled) argb(0.16f, C.ACCENT2) else 0x0DFFFFFF
        canvas.drawRoundRect(rect, h / 2f, h / 2f, fill)
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeWidth = dm(1.1f)
        stroke.color = when {
            !enabled -> 0x12FFFFFF
            active -> argb(0.8f, C.ACCENT2)
            else -> 0x33FFFFFF
        }
        canvas.drawRoundRect(rect, h / 2f, h / 2f, stroke)
        setText(dm(13.5f), if (enabled) (if (active) C.ACCENT2 else 0xFFC3D0DD.toInt()) else 0x66FFFFFF, 0.08f, 1)
        textPaint.textAlign = Paint.Align.CENTER
        val fm = textPaint.fontMetrics
        canvas.drawText(label, x, y - (fm.ascent + fm.descent) / 2f, textPaint)
        if (collect && enabled) out.add(Hit("vacPrograms", x, y, dm(36f), dm(22f), action))
    }

    /** 地图视图：圆形裁剪绘制 HA image_proxy 拉回来的地图帧 + 外圈进度弧。 */
    private fun drawVacMap(canvas: Canvas, v: VacuumInfo, states: Map<String, HassState>, rcY: Float, R: Float, accent: Int, t: Float) {
        val entity = v.mapEntity ?: return
        val stamp = states[entity]?.state?.trim().orEmpty().ifBlank { "default" }
        repo.requestMap(entity, stamp)
        val key = "$entity@$stamp"
        if (vacMapKey != key) {
            val bytes = repo.mapFrame(entity, stamp)
            if (bytes != null) {
                val bmp = try {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                } catch (e: Exception) {
                    null
                }
                if (bmp != null) {
                    vacMapBitmap = bmp
                    vacMapKey = key
                }
            }
        }
        val bmp = vacMapBitmap
        // 底圆
        fill.shader = null
        fill.style = Paint.Style.FILL
        fill.color = 0xFF0A1018.toInt()
        canvas.drawCircle(cx, rcY, R, fill)
        if (bmp != null) {
            val clip = Path()
            clip.addCircle(cx, rcY, R - dm(1f), Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clip)
            val w = bmp.width.toFloat()
            val h = bmp.height.toFloat()
            val side = min(w, h)
            val src = Rect(((w - side) / 2f).toInt(), ((h - side) / 2f).toInt(), ((w + side) / 2f).toInt(), ((h + side) / 2f).toInt())
            val inset = dm(7f)
            val dst = RectF(cx - R + inset, rcY - R + inset, cx + R - inset, rcY + R - inset)
            fill.style = Paint.Style.FILL
            fill.shader = null
            fill.isFilterBitmap = true
            fill.alpha = 242
            canvas.drawBitmap(bmp, src, dst, fill)
            fill.alpha = 255
            fill.isFilterBitmap = false
            canvas.restore()
        } else {
            setText(dm(16f), C.TEXT2, 0.08f)
            drawCentered(canvas, if (v.offline) "扫地机离线" else "地图加载中…", cx, rcY + dm(2f), dm(200f))
            setText(dm(12.5f), C.TEXT3, 0.05f)
            drawCentered(canvas, "来自 ${entity.removePrefix("image.")}", cx, rcY + dm(28f), dm(210f))
        }
        // 圆环边框 + 外圈细环 + 进度弧
        val rOut = R + dm(14f)
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeCap = Paint.Cap.BUTT
        stroke.strokeWidth = dm(1.2f)
        stroke.color = 0x1FFFFFFF
        canvas.drawCircle(cx, rcY, rOut, stroke)
        stroke.strokeWidth = dm(1.6f)
        stroke.color = argb(0.35f, accent)
        canvas.drawCircle(cx, rcY, R, stroke)
        val value = v.gauge.coerceIn(0, 100)
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeWidth = dm(4.2f)
        stroke.color = 0x1FFFFFFF
        val arcRect = RectF(cx - rOut, rcY - rOut, cx + rOut, rcY + rOut)
        canvas.drawArc(arcRect, -90f, 360f, false, stroke)
        if (!v.offline && value > 0) {
            stroke.color = argb(0.88f, accent)
            canvas.drawArc(arcRect, -90f, if (value >= 100) 359.9f else 360f * value / 100f, false, stroke)
            val a = Math.toRadians((-90f + 360f * value / 100f).toDouble())
            val pulse = 0.5f + 0.5f * sin(t * 2.4f)
            fill.shader = null
            fill.style = Paint.Style.FILL
            fill.color = argb(0.30f + 0.25f * pulse, accent)
            canvas.drawCircle(cx + rOut * cos(a).toFloat(), rcY + rOut * sin(a).toFloat(), dm(11f), fill)
            fill.color = accent
            canvas.drawCircle(cx + rOut * cos(a).toFloat(), rcY + rOut * sin(a).toFloat(), dm(5f), fill)
            fill.color = 0xFFFFFFFF.toInt()
            canvas.drawCircle(cx + rOut * cos(a).toFloat(), rcY + rOut * sin(a).toFloat(), dm(2.2f), fill)
        }
    }

    /** 一键程序面板：按 HA button.* 动态生成，每页最多 5 个圆钮。 */
    private fun drawVacPrograms(canvas: Canvas, v: VacuumInfo, accent: Int, collect: Boolean, out: MutableList<Hit>) {
        fill.shader = null
        fill.style = Paint.Style.FILL
        fill.color = 0xFF070A0E.toInt()
        canvas.drawRect(0f, 0f, cx * 2f, cy * 2f, fill)
        fill.shader = RadialGradient(
            cx, cy, dm(310f),
            intArrayOf(argb(0.14f, accent), 0x00000000), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, dm(310f), fill)
        fill.shader = null

        val pages = v.programs.chunked(5)
        vacProgramsPage = vacProgramsPage.coerceIn(0, maxOf(0, pages.size - 1))
        val items = pages.getOrNull(vacProgramsPage).orEmpty()
        val can = repo.connection.value.kind == ConnKind.CONNECTED && !v.offline

        setText(dm(19f), C.LABEL, 0.12f)
        drawCentered(canvas, "${v.name} · 一键程序", cx, cy - dm(244f), dm(300f))

        val n = items.size
        for (i in items.indices) {
            val prog = items[i]
            val deg = if (n <= 1) -90f else (i - (n - 1) / 2f) * 72f - 90f
            val rad = Math.toRadians(deg.toDouble())
            val bx = cx + dm(146f) * cos(rad).toFloat()
            val by = cy + dm(146f) * sin(rad).toFloat()
            val key = "vacProg:${prog.entityId}"
            val radius = dm(50f)
            val rr = if (pressedKey == key) radius * 0.94f else radius
            fill.shader = null
            fill.style = Paint.Style.FILL
            fill.color = if (can) 0x12FFFFFF else 0x0AFFFFFF
            canvas.drawCircle(bx, by, rr, fill)
            stroke.shader = null
            stroke.style = Paint.Style.STROKE
            stroke.strokeWidth = dm(1.5f)
            stroke.color = if (can) argb(0.55f, accent) else 0x1FFFFFFF
            canvas.drawCircle(bx, by, rr, stroke)
            val fg = if (can) 0xFFDCE7F2.toInt() else 0x66FFFFFF
            val iconRes = when {
                prog.name.contains("洗") || prog.name.contains("拖") -> R.drawable.ic_dry
                prog.name.contains("集尘") -> R.drawable.ic_fan
                prog.name.contains("回") || prog.name.contains("充") -> R.drawable.ic_home
                else -> R.drawable.ic_play
            }
            val d = icon(iconRes)
            if (d != null) {
                DrawableCompat.setTint(d, if (can) accent else fg)
                val isz = dm(28f).roundToInt()
                val top = (by - dm(27f) - isz / 2f).roundToInt()
                d.setBounds((bx - isz / 2f).roundToInt(), top, (bx + isz / 2f).roundToInt(), top + isz)
                d.draw(canvas)
            }
            setText(dm(if (prog.name.length > 4) 11.5f else 13f), fg, 0.02f, 1)
            drawCentered(canvas, prog.name, bx, by + dm(24f), dm(94f))
            if (collect && can) out.add(Hit(key, bx, by, radius * 1.15f, radius * 1.15f) {
                vacProgramsOpen = false
                repo.callService("button", "press", prog.entityId)
                invalidate()
            })
        }

        // 中央「完成」
        val cr = dm(44f)
        val crr = if (pressedKey == "vacProgsClose") cr * 0.94f else cr
        fill.shader = RadialGradient(cx, cy, crr * 1.5f, intArrayOf(argb(0.22f, accent), 0x00000000), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, crr * 1.5f, fill)
        fill.shader = null
        fill.color = 0x1A3BA7FF
        canvas.drawCircle(cx, cy, crr, fill)
        stroke.shader = null
        stroke.style = Paint.Style.STROKE
        stroke.strokeWidth = dm(1.4f)
        stroke.color = argb(0.7f, accent)
        canvas.drawCircle(cx, cy, crr, stroke)
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeWidth = dm(2.6f)
        stroke.color = C.ACCENT2
        canvas.drawLine(cx - dm(12f), cy - dm(6f), cx - dm(3f), cy + dm(3f), stroke)
        canvas.drawLine(cx - dm(3f), cy + dm(3f), cx + dm(13f), cy - dm(13f), stroke)
        setText(dm(15f), C.TEXT, 0.06f, 1)
        drawCentered(canvas, "完成", cx, cy + dm(22f), dm(70f))
        if (collect) out.add(Hit("vacProgsClose", cx, cy, cr * 1.15f, cr * 1.15f) {
            vacProgramsOpen = false
            invalidate()
        })

        if (pages.size > 1) {
            setText(dm(13.5f), C.TEXT2, 0.05f)
            drawCentered(canvas, "${vacProgramsPage + 1} / ${pages.size} · 轻点翻页", cx, cy + dm(226f), dm(220f))
            if (collect) out.add(Hit("vacProgsPage", cx, cy + dm(226f), dm(96f), dm(18f)) {
                vacProgramsPage = (vacProgramsPage + 1) % pages.size
                invalidate()
            })
        }
        if (collect) out.add(Hit("vacProgsBackdrop", cx, cy, dm(430f), dm(430f)) {
            vacProgramsOpen = false
            invalidate()
        })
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
            7 -> {
                val p = PrinterInfo.find(states)
                val st = when {
                    p == null -> "未发现打印机"
                    p.offline -> "离线"
                    p.running -> "${p.statusText} ${p.progress}%"
                    else -> p.statusText
                }
                "打印机 · $st"
            }
            8 -> {
                val v = VacuumInfo.find(states)
                val st = when {
                    v == null -> "未发现扫地机"
                    v.offline -> "离线"
                    v.showProgress -> "${v.statusText} ${v.progress}%"
                    v.battery != null -> "${v.statusText} ${v.battery}%"
                    else -> v.statusText
                }
                "扫地机 · $st"
            }
            9 -> "房间 · $connText"
            else -> "环境 · $connText"
        }
        val title = pages[pageIndex].title
        // 一键程序面板打开时，底层页面的胶囊/页点/中心都不画也不收点击，避免穿透
        val covered = page == 8 && vacProgramsOpen
        val interactive = collect && !covered
        if (!covered) {
            when {
                page == 0 -> "${title.ifBlank { "全屋" }} · $connText"
                title.isBlank() || page == 6 -> chipText
                else -> "$title · $connText"
            }.let { drawChip(canvas, dotColor, it, interactive, out) }
            if (pageCount > 1) drawDots(canvas, interactive, out)
        }
        if (interactive) {
            // 首页的中心热区与扇区选择由 drawOverview 自己收集；其余页保留原行为
            if (animator == null && page != 0) out.add(Hit("hub", cx, cy, dm(150f), dm(150f)) {
                if (page == 6) listener?.onDevices(pages[pageIndex].entity)
                if (page == 2) currentClimate()?.let { listener?.onDevices(it.first.id) } ?: listener?.onOpenSettings()
                if (page == 3) listener?.onDevices(b.mediaPlayer)
                if (page == 1 || page == 9) setLightsExpanded(!lightsExpanded)
                if (page == 8) VacuumInfo.find(states)?.let { listener?.onDevices(it.entityId) }
            })
            if ((page == 1 || page == 9) && lightsExpanded) {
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
        // 全屏设备环占满屏幕：全屋页状态胶囊收进环内顶部，其它页仍贴屏幕顶部
        val chipY = if (page == 0) homeHcy() - homeRIn() + dm(52f) else cy - dm(308.8f)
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

    private fun drawDots(canvas: Canvas, collect: Boolean, out: MutableList<Hit>) {
        // 全屋页环占满屏幕：页点收进环内底部（上方留出麦克风位置），避免压在环带与设备圆点上
        val y = if (page == 0) homeHcy() + homeRIn() - dm(74f) else cy + dm(334f)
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
        private const val HOME_CARD_AUTO_HIDE = 9000L

    }
}
