package com.orbit.hass.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.orbit.hass.MainActivity
import com.orbit.hass.data.ConnKind
import com.orbit.hass.data.EntityBindings
import com.orbit.hass.data.HassClient
import com.orbit.hass.data.HassRepository
import com.orbit.hass.data.HassState
import com.orbit.hass.web.WebConfigServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.min

/**
 * Full-screen settings sheet drawn with plain widgets so it stays readable on an 800x800 round panel.
 *
 * Three screens in one overlay:
 *  - login : Home Assistant URL + long-lived token (manual entry or phone QR)
 *  - scan  : big QR + pairing code, phone configures everything in the web page
 *  - config: room name + entity bindings, only reachable after login
 */
class SettingsOverlay(private val activity: MainActivity, private val repo: HassRepository) {

    val root = FrameLayout(activity)
    var isShowing = false
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var titleView: TextView
    private lateinit var closeBtn: TextView
    private lateinit var roomInput: EditText
    private lateinit var bindingsBox: LinearLayout
    private lateinit var webStatus: TextView
    private lateinit var qrView: QrCodeView
    private lateinit var scrollView: ScrollView
    private lateinit var pageScan: LinearLayout
    private lateinit var pageConfig: LinearLayout
    private lateinit var connInfo: TextView
    private lateinit var wifiBtn: TextView
    private lateinit var colView: LinearLayout
    private var scanTop = 0
    private var scanBottom = 0
    private var configTop = 0
    private var configBottom = 0
    private var shownQrUrl: String? = null
    private var shownWebText: String? = null
    private var scanPollJob: Job? = null
    private var scanBase: String = ""
    private var scanToken: String = ""
    private var draft: EntityBindings = repo.bindings.value
    private val webServer = WebConfigServer(activity.applicationContext, repo)

    private val px: Float get() = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * px).toInt()
    private fun dpf(v: Float): Float = v * px

    init {
        build()
        // Keep the connection line on the config page live (connecting -> connected / token invalid).
        scope.launch {
            repo.connection.collect {
                if (isShowing && ::pageConfig.isInitialized && pageConfig.visibility == View.VISIBLE) refreshConnInfo()
            }
        }
    }

    private fun build() {
        root.setBackgroundColor(0xFF070A0E.toInt())
        root.isClickable = true
        root.visibility = View.GONE

        val dm = activity.resources.displayMetrics
        val minDim = min(dm.widthPixels, dm.heightPixels).toFloat()
        val cardW = min(dpf(520f), minDim * 0.68f).toInt().coerceAtLeast(dp(240))
        // 圆屏顶部弦宽收窄：配置页有右上角「关闭」，留白要大；扫码页纯居中内容，可整体上移
        val topPad = (minDim * 0.12f).toInt()
        scanTop = (minDim * 0.048f).toInt()
        scanBottom = (minDim * 0.157f).toInt()
        configTop = topPad
        configBottom = (minDim * 0.12f).toInt()

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
        }
        scrollView = scroll
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, topPad, 0, configBottom)
        }
        colView = col
        scroll.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(
            scroll,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        val card = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            card,
            LinearLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        )

        // Header
        val headerRow = FrameLayout(activity).apply {
            minimumHeight = dp(45)
        }
        titleView = TextView(activity).apply {
            text = "Orbit"
            gravity = Gravity.CENTER
            setTextColor(0xFFF2F7FC.toInt())
            textSize = 21f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        headerRow.addView(titleView)
        closeBtn = TextView(activity).apply {
            text = "关闭"
            setTextColor(0xFF3BA7FF.toInt())
            textSize = 14f
            setPadding(dp(10), dp(8), dp(2), dp(8))
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL)
            setOnClickListener { hide() }
        }
        headerRow.addView(closeBtn)
        card.addView(headerRow)

        val subtitle = TextView(activity).apply {
            text = "Home Assistant 中控"
            gravity = Gravity.CENTER
            setTextColor(0xFF6F7D8C.toInt())
            textSize = 12f
        }
        card.addView(subtitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
            bottomMargin = dp(14)
        })

        // ---------------------------------------------------------------- page 2: QR scan
        pageScan = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        card.addView(pageScan, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val webCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dpf(14f)
                setColor(0xFF0F1722.toInt())
                setStroke(dp(1), 0xFF223043.toInt())
            }
            setPadding(dp(14), dp(14), dp(14), dp(12))
        }
        qrView = QrCodeView(activity).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = dpf(8f)
                setColor(0xFFFFFFFF.toInt())
            }
        }
        webCard.addView(qrView, LinearLayout.LayoutParams(dp(152), dp(152)))
        webStatus = TextView(activity).apply {
            textSize = 12f
            setTextColor(0xFF9FC0E0.toInt())
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
            setLineSpacing(dpf(2f), 1f)
        }
        webCard.addView(webStatus, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        pageScan.addView(webCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        wifiBtn = button("打开 Wi-Fi 设置", false) {
            try {
                activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(activity, "打不开系统设置", Toast.LENGTH_SHORT).show()
            }
        }
        wifiBtn.visibility = View.GONE
        pageScan.addView(wifiBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        val skipBtn = TextView(activity).apply {
            text = "跳过"
            gravity = Gravity.CENTER
            textSize = 13.5f
            setTextColor(0xFF9FB0C2.toInt())
            background = GradientDrawable().apply {
                cornerRadius = dpf(10f)
                setColor(0xFF121B27.toInt())
                setStroke(dp(1), 0xFF223043.toInt())
            }
            setPadding(dp(30), dp(10), dp(30), dp(10))
            isClickable = true
            setOnClickListener { hide() }
        }
        pageScan.addView(skipBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
            gravity = Gravity.CENTER_HORIZONTAL
        })

        // ---------------------------------------------------------------- config page
        pageConfig = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        card.addView(pageConfig, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        connInfo = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(0xFF9FC0E0.toInt())
            typeface = Typeface.MONOSPACE
            setPadding(dp(2), 0, 0, dp(6))
        }
        pageConfig.addView(connInfo)

        pageConfig.addView(fieldLabel("房间名称"))
        roomInput = edit("客厅", false, InputType.TYPE_CLASS_TEXT)
        pageConfig.addView(roomInput)

        pageConfig.addView(sectionLabel("实体绑定").apply {
            (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(10)
        })
        pageConfig.addView(TextView(activity).apply {
            text = "点击选择实体"
            setTextColor(0xFF6F7D8C.toInt())
            textSize = 12f
            setPadding(0, 0, 0, dp(6))
        })
        bindingsBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        pageConfig.addView(bindingsBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val configBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
            gravity = Gravity.CENTER_VERTICAL
        }
        val reloginBtn = button("重新配置", false) { viewScan() }
        val saveConfigBtn = button("保存", true) { saveConfig() }
        configBtnRow.addView(reloginBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        configBtnRow.addView(saveConfigBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        pageConfig.addView(configBtnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })

        // Footer hint
        pageConfig.addView(TextView(activity).apply {
            text = "长按中心进入设置"
            setTextColor(0xFF5F6C79.toInt())
            textSize = 11.5f
            setPadding(0, dp(18), 0, 0)
        })
    }

    private fun sectionLabel(t: String) = TextView(activity).apply {
        text = t
        setTextColor(0xFF8FA1B4.toInt())
        textSize = 11.5f
        letterSpacing = 0.16f
        setPadding(dp(2), dp(2), 0, dp(6))
    }

    private fun fieldLabel(t: String) = TextView(activity).apply {
        text = t
        setTextColor(0xFF8FA1B4.toInt())
        textSize = 12.5f
        setPadding(dp(2), dp(4), 0, 0)
    }

    private fun edit(hintText: String, mono: Boolean, inputType: Int): EditText = EditText(activity).apply {
        hint = hintText
        setHintTextColor(0xFF5F6C79.toInt())
        setTextColor(0xFFE8EEF5.toInt())
        textSize = if (mono) 12f else 14f
        if (mono) typeface = Typeface.MONOSPACE
        setSingleLine(true)
        this.inputType = inputType
        imeOptions = EditorInfo.IME_ACTION_NEXT
        background = GradientDrawable().apply {
            cornerRadius = dpf(12f)
            setColor(0xFF151D29.toInt())
            setStroke(dp(1), 0xFF223043.toInt())
        }
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
            bottomMargin = dp(10)
        }
        setSelection(text.length)
    }

    private fun button(text: String, primary: Boolean, onClick: () -> Unit): TextView = TextView(activity).apply {
        this.text = text
        gravity = Gravity.CENTER
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(if (primary) 0xFFFFFFFF.toInt() else 0xFFCFE3F7.toInt())
        background = GradientDrawable().apply {
            cornerRadius = dpf(12f)
            setColor(if (primary) 0xFF1E6FD1.toInt() else 0xFF16202E.toInt())
            setStroke(dp(1), if (primary) 0xFF2E8BFF.toInt() else 0xFF263447.toInt())
        }
        setPadding(dp(12), dp(13), dp(12), dp(13))
        isClickable = true
        setOnClickListener { onClick() }
    }

    // ---------------------------------------------------------------- page switching

    /** 扫码页：启动局域网配置服务并轮询保存结果，手机保存后自动跳到配置页。 */
    private fun viewScan() {
        pageConfig.visibility = View.GONE
        pageScan.visibility = View.VISIBLE
        closeBtn.visibility = View.GONE
        colView.setPadding(0, scanTop, 0, scanBottom)
        scrollView.scrollTo(0, 0)
        refreshWebServer()
        startScanPoll()
    }

    /** 配置页：已登录后进入，展示连接信息、房间名和实体绑定。 */
    private fun viewConfig() {
        stopScan()
        draft = repo.bindings.value
        roomInput.setText(draft.roomName)
        populateBindings()
        refreshConnInfo()
        pageScan.visibility = View.GONE
        pageConfig.visibility = View.VISIBLE
        closeBtn.visibility = View.VISIBLE
        colView.setPadding(0, configTop, 0, configBottom)
        scrollView.scrollTo(0, 0)
    }

    private fun refreshConnInfo() {
        val kind = repo.connection.value.kind
        val label = when (kind) {
            ConnKind.CONNECTED -> "已连接"
            ConnKind.CONNECTING -> "连接中"
            ConnKind.AUTH_FAILED -> "令牌无效"
            ConnKind.OFFLINE -> "离线"
            ConnKind.NOT_CONFIGURED -> "未配置"
        }
        connInfo.text = "$label · ${repo.settings.baseUrl}"
        connInfo.setTextColor(
            when (kind) {
                ConnKind.CONNECTED -> 0xFF5FD68B.toInt()
                ConnKind.AUTH_FAILED -> 0xFFFF8B7A.toInt()
                else -> 0xFF9FC0E0.toInt()
            }
        )
    }

    // ---------------------------------------------------------------- QR config server

    private fun startScanPoll() {
        scanPollJob?.cancel()
        scanBase = repo.settings.baseUrl
        scanToken = repo.settings.token
        scanPollJob = scope.launch {
            while (isActive) {
                delay(600)
                val s = repo.settings
                if (s.baseUrl != scanBase || s.token != scanToken) {
                    // Saved from the phone web page: jump straight to the entity config screen.
                    viewConfig()
                    return@launch
                }
                // 网络可能在设置页里开关/切 Wi-Fi，回到扫码页持续重查地址
                refreshWebServer()
            }
        }
    }

    private fun stopScan() {
        scanPollJob?.cancel()
        scanPollJob = null
        webServer.stop()
    }

    private fun refreshWebServer() {
        val p = webServer.start()
        if (p > 0) {
            val ips = WebConfigServer.localIps()
            val sb = StringBuilder()
            if (ips.isEmpty()) {
                sb.append("未连接网络")
                wifiBtn.visibility = View.VISIBLE
                qrView.visibility = View.GONE
                shownQrUrl = null
                qrView.setContent(null)
            } else {
                val primary = ips[0]
                val url = "http://$primary:$p"
                sb.append("配对码 ").append(webServer.pin).append("\n").append(url)
                wifiBtn.visibility = View.GONE
                qrView.visibility = View.VISIBLE
                if (shownQrUrl != url) {
                    shownQrUrl = url
                    qrView.setContent("$url/?k=${webServer.pin}")
                }
            }
            webStatus.setTextColor(0xFF9FC0E0.toInt())
            val text = sb.toString().trimEnd()
            if (shownWebText != text) {
                shownWebText = text
                webStatus.text = text
            }
        } else {
            qrView.visibility = View.GONE
            shownQrUrl = null
            qrView.setContent(null)
            wifiBtn.visibility = View.GONE
            webStatus.setTextColor(0xFFFF8B7A.toInt())
            shownWebText = "服务启动失败"
            webStatus.text = "服务启动失败"
        }
    }

    // ---------------------------------------------------------------- bindings

    private data class Slot(
        val title: String,
        val filter: (HassState) -> Boolean,
        val get: () -> String?,
        val set: (String?) -> Unit
    )

    private fun bindSlots(): List<Slot> = listOf(
        Slot("灯光 1（概览主灯）", { it.domain == "light" }, { draft.lights.getOrNull(0) }, { draft = draft.withLight(0, it) }),
        Slot("灯光 2", { it.domain == "light" }, { draft.lights.getOrNull(1) }, { draft = draft.withLight(1, it) }),
        Slot("灯光 3", { it.domain == "light" }, { draft.lights.getOrNull(2) }, { draft = draft.withLight(2, it) }),
        Slot("灯光 4", { it.domain == "light" }, { draft.lights.getOrNull(3) }, { draft = draft.withLight(3, it) }),
        Slot("空调 1", { it.domain == "climate" && !EntityBindings.isBlanket(it) }, { draft.climates.getOrNull(0) }, { draft = draft.withClimate(0, it) }),
        Slot("空调 2", { it.domain == "climate" && !EntityBindings.isBlanket(it) }, { draft.climates.getOrNull(1) }, { draft = draft.withClimate(1, it) }),
        Slot("空调 3", { it.domain == "climate" && !EntityBindings.isBlanket(it) }, { draft.climates.getOrNull(2) }, { draft = draft.withClimate(2, it) }),
        Slot("空调 4", { it.domain == "climate" && !EntityBindings.isBlanket(it) }, { draft.climates.getOrNull(3) }, { draft = draft.withClimate(3, it) }),
        Slot("水暖毯 1", { it.domain == "climate" && EntityBindings.isBlanket(it) }, { draft.blankets.getOrNull(0) }, { draft = draft.withBlanket(0, it) }),
        Slot("水暖毯 2", { it.domain == "climate" && EntityBindings.isBlanket(it) }, { draft.blankets.getOrNull(1) }, { draft = draft.withBlanket(1, it) }),
        Slot("窗帘", { it.domain == "cover" }, { draft.cover }, { draft = draft.copy(cover = it) }),
        Slot("音箱", { it.domain == "media_player" }, { draft.mediaPlayer }, { draft = draft.copy(mediaPlayer = it) }),
        Slot("场景 1", { it.domain == "scene" }, { draft.scenes.getOrNull(0) }, { draft = draft.withScene(0, it) }),
        Slot("场景 2", { it.domain == "scene" }, { draft.scenes.getOrNull(1) }, { draft = draft.withScene(1, it) }),
        Slot("场景 3", { it.domain == "scene" }, { draft.scenes.getOrNull(2) }, { draft = draft.withScene(2, it) }),
        Slot("温度传感器", { it.domain == "sensor" && it.attrString("device_class") == "temperature" }, { draft.tempSensor }, { draft = draft.copy(tempSensor = it) }),
        Slot("湿度传感器", { it.domain == "sensor" && it.attrString("device_class") == "humidity" }, { draft.humiditySensor }, { draft = draft.copy(humiditySensor = it) }),
        Slot("PM2.5 传感器", { it.domain == "sensor" && (it.attrString("device_class") == "pm25" || it.entityId.contains("pm25")) }, { draft.pm25Sensor }, { draft = draft.copy(pm25Sensor = it) }),
        Slot("CO₂ 传感器", { it.domain == "sensor" && (it.attrString("device_class") == "carbon_dioxide" || it.entityId.contains("co2")) }, { draft.co2Sensor }, { draft = draft.copy(co2Sensor = it) }),
        Slot("光照传感器", { it.domain == "sensor" && (it.attrString("device_class") == "illuminance" || it.entityId.contains("lux")) }, { draft.luxSensor }, { draft = draft.copy(luxSensor = it) })
    )

    private fun populateBindings() {
        bindingsBox.removeAllViews()
        val slots = bindSlots()
        for (slot in slots) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), dp(12), dp(2), dp(12))
                isClickable = true
            }
            val title = TextView(activity).apply {
                text = slot.title
                setTextColor(0xFFDCE6F0.toInt())
                textSize = 13.5f
            }
            row.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val valueView = TextView(activity).apply {
                textSize = 12f
                maxWidth = dp(190)
                ellipsize = TextUtils.TruncateAt.END
                setSingleLine(true)
                gravity = Gravity.END
                setPadding(dp(8), 0, 0, 0)
            }
            row.addView(valueView)

            fun refreshValue() {
                val id = slot.get()
                val name = if (id == null) "未绑定" else (repo.states.value[id]?.friendlyName ?: id)
                valueView.text = name
                valueView.setTextColor(if (id == null) 0xFF6F7D8C.toInt() else 0xFF3BA7FF.toInt())
            }
            refreshValue()

            row.setOnClickListener {
                showPicker(slot.title, slot, valueView)
            }
            bindingsBox.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            val divider = View(activity).apply { setBackgroundColor(0xFF1A2432.toInt()) }
            bindingsBox.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        }
    }

    private fun showPicker(title: String, slot: Slot, valueView: TextView) {
        val candidates = repo.states.value.values
            .filter(slot.filter)
            .sortedBy { it.friendlyName.lowercase() }
        if (candidates.isEmpty()) {
            Toast.makeText(activity, "还没有实体列表：先登录成功，等连接上后再来选", Toast.LENGTH_LONG).show()
            return
        }
        val current = slot.get()
        val labels = ArrayList<String>()
        val ids = ArrayList<String?>()
        labels.add("不绑定")
        ids.add(null)
        for (c in candidates) {
            val mark = if (c.entityId == current) "✓ " else ""
            labels.add("$mark${c.friendlyName} · ${c.entityId}")
            ids.add(c.entityId)
        }
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, which ->
                val picked = ids[which]
                slot.set(picked)
                val name = if (picked == null) "未绑定" else (repo.states.value[picked]?.friendlyName ?: picked)
                valueView.text = name
                valueView.setTextColor(if (picked == null) 0xFF6F7D8C.toInt() else 0xFF3BA7FF.toInt())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 配置页保存：只更新房间名 + 实体绑定，不动连接。 */
    private fun saveConfig() {
        if (!repo.isConfigured) {
            viewScan()
            return
        }
        val room = roomInput.text.toString().trim().ifBlank { "客厅" }
        repo.updateBindings(draft.copy(roomName = room))
        hide()
    }

    // ---------------------------------------------------------------- show / hide

    fun show() {
        draft = repo.bindings.value
        roomInput.setText(draft.roomName)
        // 未配置：直接进扫码页（名字 + 二维码 + 跳过）；已配置：进配置页。
        if (repo.isConfigured) viewConfig() else viewScan()
        root.visibility = View.VISIBLE
        isShowing = true
    }

    /** 从系统 Wi-Fi 设置返回时立刻重查本机地址，不等下一次轮询。 */
    fun onHostResume() {
        if (isShowing && ::pageScan.isInitialized && pageScan.visibility == View.VISIBLE) refreshWebServer()
    }

    fun hide() {
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(root.windowToken, 0)
        stopScan()
        root.visibility = View.GONE
        isShowing = false
    }

    fun release() {
        stopScan()
        scope.cancel()
    }
}
