package com.orbit.hass.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.orbit.hass.MainActivity
import com.orbit.hass.data.HassRepository
import com.orbit.hass.data.VoiceEndpoint
import com.orbit.hass.web.WebConfigServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.min

/** Only the phone-pairing screen runs a web server. All other settings stay local. */
class SettingsOverlay(private val activity: MainActivity, private val repo: HassRepository) {

    val root = FrameLayout(activity)
    var isShowing = false
        private set
    var voiceEnabled: () -> Boolean = { false }
    var speechEnabled: () -> Boolean = { false }
    var setVoice: (Boolean) -> Unit = {}
    var setSpeech: (Boolean) -> Unit = {}
    var onVisibilityChanged: (Boolean) -> Unit = {}

    private val quick = QuickSettings(activity)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var webStatus: TextView
    private lateinit var qrView: QrCodeView
    private lateinit var scrollView: ScrollView
    private lateinit var pageScan: LinearLayout
    private lateinit var wifiBtn: TextView
    private var scanTop = 0
    private var scanBottom = 0
    private var shownQrUrl: String? = null
    private var shownWebText: String? = null
    private var scanPollJob: Job? = null
    private val webServer = WebConfigServer(activity.applicationContext, repo)

    private val px: Float get() = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * px).toInt()
    private fun dpf(v: Float): Float = v * px

    init {
        build()
    }

    private fun build() {
        root.setBackgroundColor(0xFF070A0E.toInt())
        root.isClickable = true
        root.visibility = View.GONE
        root.addView(quick, FrameLayout.LayoutParams(-1, -1))
        quick.onDone = { hide() }
        quick.onPair = { showScan() }
        quick.onVoice = {
            if (voiceEnabled()) {
                setVoice(false)
                refreshQuick()
            } else {
                val settings = repo.settings
                val problem = VoiceEndpoint.problem(settings.baseUrl, settings.insecureTls)
                quick.askVoice(settings.baseUrl, problem) {
                    val live = repo.settings
                    if (live.baseUrl == settings.baseUrl && live.insecureTls == settings.insecureTls &&
                        live.authUser == settings.authUser && repo.isConfigured) {
                        setVoice(true)
                    } else {
                        Toast.makeText(activity, "连接已更改，请重新确认", Toast.LENGTH_SHORT).show()
                    }
                    refreshQuick()
                }
            }
        }
        quick.onSpeech = {
            setSpeech(!speechEnabled())
            refreshQuick()
        }
        quick.onStandby = {
            val current = repo.bindings.value
            val seconds = when (current.standbySeconds) {
                30 -> 60
                60 -> 180
                180 -> 300
                300 -> 0
                else -> 30
            }
            repo.updateBindings(current.copy(standbySeconds = seconds))
            refreshQuick()
        }

        val dm = activity.resources.displayMetrics
        val minDim = min(dm.widthPixels, dm.heightPixels).toFloat()
        val cardW = min(dpf(520f), minDim * 0.68f).toInt().coerceAtLeast(dp(240))
        scanTop = (minDim * 0.065f).toInt()
        scanBottom = (minDim * 0.13f).toInt()

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
        }
        scrollView = scroll
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, scanTop, 0, scanBottom)
        }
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

        card.addView(TextView(activity).apply {
            text = "手机扫码配置"
            gravity = Gravity.CENTER
            setTextColor(0xFFF2F7FC.toInt())
            textSize = 21f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })

        val subtitle = TextView(activity).apply {
            text = "表盘布局 · 房间名称 · 设备绑定"
            gravity = Gravity.CENTER
            setTextColor(0xFFBACADD.toInt())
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
            text = "返回"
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
            setOnClickListener { handleBack() }
        }
        pageScan.addView(skipBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
            gravity = Gravity.CENTER_HORIZONTAL
        })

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

    // ---------------------------------------------------------------- QR config server

    private fun startScanPoll() {
        scanPollJob?.cancel()
        val revision = webServer.savedRevision
        scanPollJob = scope.launch {
            while (isActive) {
                delay(600)
                if (webServer.savedRevision != revision) {
                    hide()
                    Toast.makeText(activity, "已保存配置", Toast.LENGTH_SHORT).show()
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
        shownQrUrl = null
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

    fun show() {
        if (isShowing) return
        isShowing = true
        onVisibilityChanged(true)
        // 淡入 + 轻微放大，避免全屏设置硬切弹出
        root.animate().cancel()
        root.visibility = View.VISIBLE
        root.alpha = 0f
        root.scaleX = 0.94f
        root.scaleY = 0.94f
        root.animate()
            .alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(200)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .start()
        if (repo.isConfigured) showQuick() else showScan()
    }

    private fun showScan() {
        quick.visibility = View.GONE
        scrollView.visibility = View.VISIBLE
        pageScan.visibility = View.VISIBLE
        scrollView.scrollTo(0, 0)
        refreshWebServer()
        startScanPoll()
    }

    private fun showQuick() {
        if (pageScan.visibility == View.VISIBLE) stopScan()
        pageScan.visibility = View.GONE
        scrollView.visibility = View.GONE
        quick.visibility = View.VISIBLE
        quick.dismissPrompt()
        refreshQuick()
    }

    fun refreshQuick() {
        if (isShowing && quick.visibility == View.VISIBLE) {
            quick.update(voiceEnabled(), speechEnabled(), repo.bindings.value.standbySeconds)
        }
    }

    fun handleBack(): Boolean {
        if (!isShowing) return false
        if (quick.dismissPrompt()) return true
        if (pageScan.visibility == View.VISIBLE && repo.isConfigured) showQuick() else hide()
        return true
    }

    /** 从系统 Wi-Fi 设置返回时立刻重查本机地址，不等下一次轮询。 */
    fun onHostResume() {
        if (!isShowing) return
        if (pageScan.visibility == View.VISIBLE) refreshWebServer() else refreshQuick()
    }

    fun hide() {
        if (!isShowing) return
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(root.windowToken, 0)
        stopScan()
        pageScan.visibility = View.GONE
        quick.dismissPrompt()
        isShowing = false
        onVisibilityChanged(false)
        root.animate().cancel()
        root.animate()
            .alpha(0f).scaleX(0.97f).scaleY(0.97f)
            .setDuration(150)
            .setInterpolator(DecelerateInterpolator(1.4f))
            .withEndAction {
                if (!isShowing) {
                    root.visibility = View.GONE
                    root.alpha = 1f
                    root.scaleX = 1f
                    root.scaleY = 1f
                }
            }
            .start()
    }

    fun release() {
        stopScan()
        scope.cancel()
    }
}
