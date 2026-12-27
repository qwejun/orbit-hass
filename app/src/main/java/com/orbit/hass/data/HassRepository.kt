package com.orbit.hass.data

import android.content.Context
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.orbit.hass.settings.AppSettings
import com.orbit.hass.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.atomic.AtomicInteger

enum class ConnKind { NOT_CONFIGURED, CONNECTING, CONNECTED, AUTH_FAILED, OFFLINE }

data class ConnState(val kind: ConnKind, val detail: String = "")

/**
 * Single source of truth: owns the WebSocket, the state map and all service calls.
 * Survives activity recreation because it lives in the Application.
 */
class HassRepository(context: Context) {
    val store = SettingsStore(context)

    var settings: AppSettings = store.load()
        private set

    private val _states = MutableStateFlow<Map<String, HassState>>(emptyMap())
    val states: StateFlow<Map<String, HassState>> = _states

    private val _bindings = MutableStateFlow(settings.bindings)
    val bindings: StateFlow<EntityBindings> = _bindings

    private val _connection = MutableStateFlow(ConnState(ConnKind.NOT_CONFIGURED))
    val connection: StateFlow<ConnState> = _connection

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events: SharedFlow<String> = _events

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val subId = AtomicInteger(1)

    @Volatile private var client: HassClient? = null
    @Volatile private var ws: WebSocket? = null
    @Volatile private var running = false
    @Volatile private var attempt = 0
    private var reconnectJob: Job? = null
    private val tokenMutex = Mutex()

    val isConfigured: Boolean get() =
        settings.baseUrl.isNotBlank() && (settings.token.isNotBlank() || settings.refreshToken.isNotBlank())

    fun start() {
        running = true
        restart()
    }

    fun stop() {
        running = false
        reconnectJob?.cancel()
        ws?.cancel()
        ws = null
        _connection.value = ConnState(if (isConfigured) ConnKind.OFFLINE else ConnKind.NOT_CONFIGURED)
    }

    /** Reload saved settings and reconnect from scratch. */
    fun restart() {
        reconnectJob?.cancel()
        ws?.cancel()
        ws = null
        attempt = 0
        settings = store.load()
        _bindings.value = settings.bindings
        if (!isConfigured) {
            client = null
            _connection.value = ConnState(ConnKind.NOT_CONFIGURED)
            return
        }
        connectNow()
    }

    fun saveSettings(baseUrl: String, token: String, bindings: EntityBindings, insecureTls: Boolean = false) {
        settings = AppSettings(HassClient.normalizeBase(baseUrl), token.trim(), bindings, insecureTls)
        store.save(settings)
        _bindings.value = bindings
        restart()
    }

    /** 账号密码登录保存：access_token 短期有效，refreshToken 用于自动续期。 */
    fun saveLogin(
        baseUrl: String,
        accessToken: String,
        refreshToken: String,
        expiresAt: Long,
        username: String,
        bindings: EntityBindings,
        insecureTls: Boolean = false
    ) {
        settings = AppSettings(
            baseUrl = HassClient.normalizeBase(baseUrl),
            token = accessToken.trim(),
            bindings = bindings,
            insecureTls = insecureTls,
            refreshToken = refreshToken.trim(),
            tokenExpiresAt = expiresAt,
            authUser = username.trim()
        )
        store.save(settings)
        _bindings.value = bindings
        restart()
    }

    /** 账号密码登录的 access_token 快过期时先刷新；长期令牌模式直接返回。 */
    private suspend fun freshToken(): String = tokenMutex.withLock {
        val s = settings
        val now = System.currentTimeMillis() / 1000
        val expiring = s.tokenExpiresAt > 0 && s.tokenExpiresAt <= now + 60
        if (s.refreshToken.isBlank() || (s.token.isNotBlank() && !expiring)) return s.token
        val r = HassClient.refreshToken(s.baseUrl, s.refreshToken, s.insecureTls)
        if (r.ok) {
            val next = s.copy(
                token = r.accessToken,
                refreshToken = r.refreshToken.ifBlank { s.refreshToken },
                tokenExpiresAt = r.expiresAt
            )
            settings = next
            store.save(next)
            next.token
        } else {
            // 刷新失败：保留旧令牌，后续 REST 401 会切到「令牌无效」，提示用户重新登录
            s.token
        }
    }

    private suspend fun buildClient(): HassClient? {
        val token = freshToken()
        val s = settings
        if (s.baseUrl.isBlank() || token.isBlank()) return null
        return HassClient(s.baseUrl, token, s.insecureTls)
    }

    fun updateBindings(b: EntityBindings) {
        _bindings.value = b
        settings = settings.copy(bindings = b)
        store.saveBindings(b)
    }

    private fun connectNow() {
        if (!running) return
        reconnectJob?.cancel()
        _connection.value = ConnState(ConnKind.CONNECTING)
        reconnectJob = scope.launch {
            var c = buildClient() ?: return@launch
            client = c
            var res = c.getStates()
            if (res.code == 401) {
                _connection.value = ConnState(ConnKind.AUTH_FAILED, "令牌无效")
                return@launch
            }
            // https with a self-signed / private-CA certificate: trust once and retry.
            if (!res.ok && c.isHttps && !c.insecureTls && HassClient.isCertError(res.error)) {
                val next = settings.copy(insecureTls = true)
                settings = next
                store.save(next)
                c = HassClient(next.baseUrl, next.token, true)
                client = c
                res = c.getStates()
                if (res.code == 401) {
                    _connection.value = ConnState(ConnKind.AUTH_FAILED, "令牌无效")
                    return@launch
                }
            }
            val list = res.value
            if (res.ok && list != null) {
                _states.value = list.associateBy { it.entityId }
                runAutoBind()
            }
            if (!running) return@launch
            openSocket(c)
        }
    }

    private fun openSocket(c: HassClient) {
        val token = c.token
        ws?.cancel()
        val socket = c.socketClient.newWebSocket(
            Request.Builder().url(c.wsUrl).build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val obj = try {
                        JsonParser.parseString(text).asJsonObject
                    } catch (e: Exception) {
                        return
                    }
                    when (obj.get("type")?.takeIf { it.isJsonPrimitive }?.asString) {
                        "auth_required" -> {
                            val auth = JsonObject().apply {
                                addProperty("type", "auth")
                                addProperty("access_token", token)
                            }
                            webSocket.send(auth.toString())
                        }
                        "auth_ok" -> {
                            attempt = 0
                            if (ws === webSocket) {
                                _connection.value = ConnState(ConnKind.CONNECTED)
                            }
                            val sub = JsonObject().apply {
                                addProperty("id", subId.incrementAndGet())
                                addProperty("type", "subscribe_events")
                                addProperty("event_type", "state_changed")
                            }
                            webSocket.send(sub.toString())
                            if (_states.value.isEmpty()) refreshStates()
                        }
                        "auth_invalid" -> {
                            if (ws === webSocket) {
                                _connection.value = ConnState(ConnKind.AUTH_FAILED, "令牌无效")
                                ws = null
                            }
                            webSocket.cancel()
                        }
                        "event" -> handleEvent(obj)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (ws === webSocket) {
                        ws = null
                        scheduleReconnect()
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (ws === webSocket) {
                        ws = null
                        scheduleReconnect()
                    }
                }
            }
        )
        ws = socket
    }

    private fun handleEvent(obj: JsonObject) {
        val event = obj.get("event")?.takeIf { it.isJsonObject }?.asJsonObject ?: return
        val data = event.get("data")?.takeIf { it.isJsonObject }?.asJsonObject ?: return
        val entityId = data.get("entity_id")?.takeIf { it.isJsonPrimitive }?.asString ?: return
        val newState = data.get("new_state")
        if (newState == null || newState.isJsonNull || !newState.isJsonObject) {
            _states.update { it - entityId }
            return
        }
        val st = try {
            HassState.fromJson(newState.asJsonObject)
        } catch (e: Exception) {
            return
        }
        if (st.entityId.isEmpty()) return
        _states.update { it + (entityId to st) }
    }

    private fun scheduleReconnect() {
        if (!running) return
        if (_connection.value.kind == ConnKind.AUTH_FAILED) return
        attempt++
        val backoff = minOf(30_000L, 1000L shl minOf(attempt, 5))
        _connection.value = ConnState(ConnKind.OFFLINE, "连接中断，重连中")
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(backoff)
            if (running) connectNow()
        }
    }

    fun refreshStates() {
        scope.launch {
            val c = buildClient() ?: return@launch
            client = c
            val res = c.getStates()
            if (res.code == 401) {
                _connection.value = ConnState(ConnKind.AUTH_FAILED, "令牌无效")
                return@launch
            }
            if (res.ok && res.value != null) {
                _states.value = res.value.associateBy { it.entityId }
                runAutoBind()
            }
        }
    }

    private fun runAutoBind() {
        val cur = _bindings.value
        val next = EntityBindings.autoBind(_states.value.values.toList(), cur)
        if (next != cur) {
            _bindings.value = next
            settings = settings.copy(bindings = next)
            store.saveBindings(next)
        }
    }

    /**
     * Fire a service call. Errors surface as toast events; a 401 flips the connection state.
     */
    fun callService(domain: String, service: String, entityId: String? = null, extra: Map<String, Any?> = emptyMap()) {
        scope.launch {
            val c = buildClient()
            if (c == null) {
                _events.tryEmit("未配置 Home Assistant 连接")
                return@launch
            }
            client = c
            val data = LinkedHashMap<String, Any?>()
            if (entityId != null) data["entity_id"] = entityId
            data.putAll(extra)
            val res = c.callService(domain, service, data)
            when {
                !res.ok -> {
                    if (res.code == 401) {
                        _connection.value = ConnState(ConnKind.AUTH_FAILED, "令牌无效")
                    }
                    _events.tryEmit(res.error ?: "操作失败")
                }
                _connection.value.kind != ConnKind.CONNECTED -> refreshStates()
            }
        }
    }
}
