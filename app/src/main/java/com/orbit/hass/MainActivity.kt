package com.orbit.hass

import android.Manifest
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import com.orbit.hass.ui.VoiceView
import com.orbit.hass.voice.VoiceController
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.view.MotionEvent
import com.orbit.hass.data.StandbyTimer
import android.os.Looper
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.orbit.hass.data.HassRepository
import com.orbit.hass.ui.DeviceLibrary
import com.orbit.hass.ui.DialPagerView
import com.orbit.hass.ui.SettingsOverlay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity(), DialPagerView.Listener {

    private lateinit var repo: HassRepository
    private lateinit var library: DeviceLibrary
    private lateinit var dial: DialPagerView
    private lateinit var voiceView: VoiceView
    private lateinit var overlay: SettingsOverlay
    private lateinit var voice: VoiceController
    private var resumed = false
    private var pendingMicAccount: String? = null
    private val requestMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val account = pendingMicAccount
        pendingMicAccount = null
        if (account != null && account == voice.account() && overlay.isShowing) {
            voice.setEnabled(granted)
            if (!granted) onToast("未授权麦克风，免触唤醒已关闭")
            overlay.refreshQuick()
        }
    }

    private fun syncVoice() {
        if (!::voice.isInitialized) return
        if (::voiceView.isInitialized && ::dial.isInitialized) voiceView.setMicInside(dial.homeMicInside)
        voice.sync(resumed && hasWindowFocus() && !overlay.isShowing &&
            library.visibility != View.VISIBLE && !dial.choosingFunction, dial.inStandby)
    }

    // 主表盘此刻是否在前台可见且无遮挡，可用于自动翻页
    private fun canAutoJump(): Boolean = resumed && hasWindowFocus() && !overlay.isShowing &&
        library.visibility != View.VISIBLE && !dial.choosingFunction

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        syncVoice()
    }

    private val handler = Handler(Looper.getMainLooper())
    private val idle = StandbyTimer()
    private val ticker = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val blocked = voice.busy || overlay.isShowing || !hasWindowFocus() || !repo.isConfigured || dial.inStandby
            if (idle.due(now, repo.bindings.value.standbySeconds, blocked)) {
                library.dismissForStandby()
                dial.enterStandby()
            }
            syncVoice()
            // 打印开始后等回到主界面再自动翻到打印机页（弹层/设备库/未聚焦时先挂起）
            dial.onPrinterStates(repo.states.value, canAutoJump())
            dial.onVacuumStates(repo.states.value, canAutoJump())
            dial.invalidate()
            handler.postDelayed(this, 1000L - System.currentTimeMillis() % 1000L)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> idle.activity(SystemClock.uptimeMillis(), true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> idle.activity(SystemClock.uptimeMillis())
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) syncVoice()
        return handled
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = (application as OrbitApp).repo

        dial = DialPagerView(this).apply {
            attach(repo, this@MainActivity)
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF070A0E.toInt())
        }
        root.addView(dial, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        voiceView = VoiceView(this)
        root.addView(voiceView, FrameLayout.LayoutParams(-1, -1))
        library = DeviceLibrary(this, repo)
        library.onTyping = { idle.activity(SystemClock.uptimeMillis()) }
        root.addView(library, FrameLayout.LayoutParams(-1, -1))
        overlay = SettingsOverlay(this, repo)
        root.addView(overlay.root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        voice = VoiceController(this, repo, lifecycleScope, voiceView) { dial.cancelForVoice() }
        dial.onPickerChanged = ::syncVoice
        library.onVisibilityChanged = ::syncVoice
        overlay.onVisibilityChanged = { syncVoice() }
        overlay.voiceEnabled = { voice.enabled }
        overlay.speechEnabled = { voice.speech }
        overlay.setSpeech = { voice.speech = it }
        overlay.setVoice = { enable ->
            if (enable && !voice.permitted()) {
                pendingMicAccount = voice.account()
                requestMic.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                pendingMicAccount = null
                voice.setEnabled(enable)
            }
        }
        setContentView(root)

        setupFullScreen()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // 待机时钟也显示天气和室内温湿度，状态变化时待机状态下同样要重绘
                launch { repo.rooms.collect { dial.invalidate(); library.refresh() } }
                launch { repo.states.collect { dial.onPrinterStates(it, canAutoJump()); dial.onVacuumStates(it, canAutoJump()); dial.invalidate(); library.refresh() } }
                launch { repo.connection.collect { syncVoice(); dial.invalidate(); library.refresh() } }
                launch { repo.mapVersion.collect { dial.invalidate() } }
                launch { repo.bindings.collect { overlay.refreshQuick(); dial.invalidate(); library.refresh() } }
                launch {
                    repo.events.collect {
                        Toast.makeText(this@MainActivity, it, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        if (!repo.isConfigured) {
            handler.postDelayed({ if (!isFinishing) overlay.show() }, 500)
        }
    }

    private fun setupFullScreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        syncVoice()
        idle.activity(SystemClock.uptimeMillis())
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        if (::overlay.isInitialized) overlay.onHostResume()
    }

    override fun onPause() {
        resumed = false
        syncVoice()
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::voice.isInitialized) voice.stop()
        if (::overlay.isInitialized) overlay.release()
        super.onDestroy()
    }

    override fun onDevices(id: String?) {
        if (repo.isConfigured) library.open(id) else overlay.show()
    }

    override fun onOpenSettings() {
        overlay.show()
    }

    override fun onToast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        idle.activity(SystemClock.uptimeMillis())
        if (::overlay.isInitialized && overlay.isShowing) {
            overlay.handleBack()
        } else if (::voice.isInitialized && voice.dismiss()) {
            return
        } else if (library.back()) {
            return
        } else if (::dial.isInitialized && dial.handleBack()) {
            // handled by dial
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }
}
