package com.orbit.hass.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.orbit.hass.data.AssistSession
import com.orbit.hass.data.AssistSession.Signal
import com.orbit.hass.data.ConnKind
import com.orbit.hass.data.HassRepository
import com.orbit.hass.data.VoiceEndpoint
import com.orbit.hass.settings.AppSettings
import com.orbit.hass.ui.VoiceView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest

/** Foreground only. The pairing server cannot read or enable local microphone consent. */
class VoiceController(
    private val context: Context,
    private val repo: HassRepository,
    private val scope: CoroutineScope,
    private val view: VoiceView,
    private val interruptGesture: () -> Unit
) {
    private val prefs = context.getSharedPreferences("orbit_voice", Context.MODE_PRIVATE)
    private val audio = VoiceAudio(context)
    private val main = Handler(Looper.getMainLooper())
    private var task: Job? = null
    private var session: AssistSession? = null
    private var epoch = 0
    private var active = false
    private var clock = false
    private var phase = "off"
    private var message = ""
    private var recording = false
    private var attempt = 0
    private var timeout: Runnable? = null
    private var cachedSettings: AppSettings? = null
    private var identity = ""
    private var consent = prefs.getString("account", null)
    private var allowed = false
    private var lastProblem = ""
    val busy get() = phase == "listening" || phase == "thinking" || phase == "reply"
    val enabled get() = repo.isConfigured && consent != null && consent == account()
    var speech: Boolean
        get() = prefs.getBoolean("speech", true)
        set(value) { prefs.edit().putBoolean("speech", value).apply() }

    init {
        view.onListen = { onMicTap() }
        view.onMute = {
            setEnabled(false)
            Toast.makeText(context, "麦克风已关闭", Toast.LENGTH_SHORT).show()
        }
        view.onDismiss = { dismiss() }
    }

    // Mic button: waiting starts a command right away, error retries the connection.
    private fun onMicTap() {
        when (phase) {
            "waiting" -> if (session?.startListening() != true) connect()
            "error" -> {
                lastProblem = ""
                connect()
            }
        }
    }

    // A new server or user must not inherit a different household's permission.
    fun account(): String {
        val s = repo.settings
        if (cachedSettings !== s) {
            val subject = if (s.authUser.isBlank()) "token:" + s.token else "user:" + s.authUser
            val bytes = (s.baseUrl + "\n" + subject).toByteArray(Charsets.UTF_8)
            identity = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes), Base64.NO_WRAP)
            cachedSettings = s
        }
        return identity
    }

    fun permitted() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    fun setEnabled(value: Boolean) {
        consent = if (value && permitted() && repo.isConfigured) account() else null
        prefs.edit().putString("account", consent).apply()
        stop()
        sync(allowed, clock)
    }

    fun sync(foreground: Boolean, isClock: Boolean) {
        allowed = foreground
        if (clock != isClock) {
            clock = isClock
            view.show(phase, message, 0f, isClock)
        }
        if (!foreground || !enabled || repo.connection.value.kind != ConnKind.CONNECTED) {
            if (active) stop()
            return
        }
        if (active) return
        active = true
        attempt = 0
        connect()
    }

    private fun show(state: String, text: String = "", level: Float = 0f) {
        phase = state
        message = text
        view.show(state, text, level, clock)
    }

    private fun connect() {
        if (!active || !enabled || !allowed) return
        if (!permitted()) return problem("麦克风未授权", false)
        val s = repo.settings
        VoiceEndpoint.problem(s.baseUrl, s.insecureTls)?.let { return problem(it, false) }
        val id = ++epoch
        show("connecting")
        timer(16000) { problem("语音连接超时", true) }
        task = scope.launch {
            val client = withContext(Dispatchers.IO) { repo.voiceClient() }
            if (id != epoch) return@launch
            if (!enabled || client == null || client.baseUrl != s.baseUrl)
                return@launch problem("语音连接不可用", true)
            try {
                val next = AssistSession(client, speech, { f ->
                    main.post { if (epoch == id) f() }
                }) { signal -> if (id == epoch) handle(signal) }
                session = next
                next.open()
            } catch (_: IllegalArgumentException) {
                problem("请检查 HA 地址", false)
            }
        }
    }

    private fun handle(signal: Signal) {
        when (signal) {
            is Signal.Ready -> {
                clearTimer()
                attempt = 0
                lastProblem = ""
                show("waiting", signal.keyword)
                if (!recording) {
                    recording = true
                    audio.listen({ bytes, level ->
                        if (!enabled || !allowed || repo.connection.value.kind != ConnKind.CONNECTED) stop()
                        else {
                            session?.accept(bytes)
                            if (phase == "listening") view.show(phase, message, level, clock)
                        }
                    }, { problem(it, false) })
                }
            }
            Signal.Checking -> {
                show("waiting", "识别唤醒词")
                timer(12000) { problem("唤醒检测超时", true) }
            }
            Signal.Listening -> {
                interruptGesture()
                show("listening", "请说")
                timer(22000) { problem("未听到指令", true) }
            }
            is Signal.Thinking -> {
                muteCapture()
                show("thinking", signal.transcript)
                timer(60000) { problem("等待回复超时", true) }
            }
            is Signal.Answer -> {
                clearTimer()
                muteCapture()
                show("reply", signal.text)
                if (speech && signal.url != null) {
                    audio.speak(repo.settings.baseUrl, signal.url) { played ->
                        if (!played) Toast.makeText(context, "播报不可用，已显示字幕", Toast.LENGTH_SHORT).show()
                        timer(if (played) 850 else 4200) { session?.resumeAfterAnswer() }
                    }
                } else timer(4200) { session?.resumeAfterAnswer() }
            }
            is Signal.Problem -> {
                // 语音新开 WebSocket 认证失败时，顺手用 REST 复核一次令牌；失效则切到「令牌无效」提示重新登录
                if (signal.text == "语音认证失败") repo.refreshStates()
                problem(signal.text, signal.retry)
            }
        }
    }

    private fun muteCapture() {
        audio.stopListening()
        recording = false
    }

    private fun timer(delay: Long, action: () -> Unit) {
        clearTimer()
        val id = epoch
        timeout = Runnable { if (epoch == id) action() }.also { main.postDelayed(it, delay) }
    }

    private fun clearTimer() {
        timeout?.let { main.removeCallbacks(it) }
        timeout = null
    }

    private fun problem(reason: String, retry: Boolean) {
        disconnect()
        show("error", reason)
        if (reason != lastProblem) {
            lastProblem = reason
            Toast.makeText(context, reason, Toast.LENGTH_SHORT).show()
        }
        if (retry && active) {
            attempt = (attempt + 1).coerceAtMost(5)
            timer(1000L shl attempt) { connect() }
        }
    }

    fun dismiss(): Boolean {
        if (!busy) return false
        disconnect()
        show("connecting")
        timer(500) { connect() }
        return true
    }

    private fun disconnect() {
        ++epoch
        clearTimer()
        task?.cancel()
        task = null
        session?.close()
        session = null
        audio.release()
        recording = false
    }

    fun stop() {
        active = false
        disconnect()
        show("off")
    }
}
