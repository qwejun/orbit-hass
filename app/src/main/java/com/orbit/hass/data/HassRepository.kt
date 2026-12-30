package com.orbit.hass.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.orbit.hass.settings.AppSettings
import com.orbit.hass.settings.SettingsStore
import kotlinx.coroutines.CancellationException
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

enum class ConnKind { NOT_CONFIGURED, CONNECTING, CONNECTED, AUTH_FAILED, OFFLINE }

data class ConnState(val kind: ConnKind, val detail: String = "")

/**
 * Single source of truth: owns the WebSocket, the state map and all service calls.
 * Survives activity recreation because it lives in the Application.
 */
class HassRepository(context: Context) {
    private val appContext = context.applicationContext
    val store = SettingsStore(context)

    @Volatile var settings: AppSettings = store.load()
        private set

    private val _states = MutableStateFlow<Map<String, HassState>>(emptyMap())
    val states: StateFlow<Map<String, HassState>> = _states

    private val _rooms = MutableStateFlow<Rooms>(emptyMap())
    @Volatile var groups = emptyMap<String, List<String>>()
        private set
    val rooms: StateFlow<Rooms> = _rooms
    @Volatile private var directory: RoomDirectory? = null
    private val _bindings = MutableStateFlow(settings.bindings)
    val bindings: StateFlow<EntityBindings> = _bindings

    private val _connection = MutableStateFlow(ConnState(ConnKind.NOT_CONFIGURED))
    val connection: StateFlow<ConnState> = _connection

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events: SharedFlow<String> = _events

    // 扫地机地图帧缓存：按 entityId 保存“最近一次成功的 HA image 状态戳 + PNG 字节”
    private data class MapFrame(val stamp: String, val bytes: ByteArray)
    private val mapFrames = ConcurrentHashMap<String, MapFrame>()
    private val mapBusy = ConcurrentHashMap<String, String>()
    private val mapFailedAt = ConcurrentHashMap<String, Long>()
    private val _mapVersion = MutableStateFlow(0)
    val mapVersion: StateFlow<Int> = _mapVersion

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val subId = AtomicInteger(1)

    @Volatile private var client: HassClient? = null
    @Volatile private var ws: WebSocket? = null
    @Volatile private var running = false
    @Volatile private var attempt = 0
    private val generation = AtomicInteger()
    private var reconnectJob: Job? = null
    private var watchdog: Job? = null
    private var networkJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val tokenMutex = Mutex()

    val isConfigured: Boolean get() =
        settings.baseUrl.isNotBlank() && (settings.token.isNotBlank() || settings.refreshToken.isNotBlank())

    fun start() {
        running = true
        registerNetworkCallback()
        restart()
    }

    fun stop() {
        running = false
        generation.incrementAndGet()
        watchdog?.cancel()
        watchdog = null
        networkJob?.cancel()
        networkJob = null
        unregisterNetworkCallback()
        reconnectJob?.cancel()
        ws?.cancel()
        ws = null
        directory = null
        _connection.value = ConnState(if (isConfigured) ConnKind.OFFLINE else ConnKind.NOT_CONFIGURED)
    }

    /** Reload saved settings and reconnect from scratch. */
    fun restart() {
        generation.incrementAndGet()
        watchdog?.cancel()
        watchdog = null
        networkJob?.cancel()
        networkJob = null
        reconnectJob?.cancel()
        ws?.cancel()
        ws = null
        attempt = 0
        directory = null
        groups = emptyMap()
        _rooms.value = emptyMap()
        _states.value = emptyMap()
        settings = store.load()
        _bindings.value = settings.bindings
        if (!isConfigured) {
            client = null
            _connection.value = ConnState(ConnKind.NOT_CONFIGURED)
            return
        }
        connectNow()
    }

    /**
     * Android 5.1 的老设备上 Wi-Fi 掉线恢复或开机后才联网时，OkHttp 的阻塞调用可能卡住，
     * 连接状态就停在“连接中”。这里监听默认网络可用事件，通知到达时立刻重新发起连接；
     * 连接阶段另有看门狗（见 connectNow）兜底。
     */
    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!running) return
                networkJob?.cancel()
                networkJob = scope.launch {
                    delay(400)
                    if (!running || !isConfigured) return@launch
                    val kind = _connection.value.kind
                    if (kind == ConnKind.CONNECTED || kind == ConnKind.AUTH_FAILED) return@launch
                    attempt = 0
                    ws?.cancel()
                    ws = null
                    connectNow()
                }
            }
        }
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, cb)
            networkCallback = cb
        } catch (_: Exception) {
            networkCallback = null
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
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
        // expiresAt 正常应由设备时钟算出（有效期 1800 秒）；若比 now+1860 还远，说明写入时用了别的时钟（或设备时钟回拨），按过期处理先刷新
        val expiring = s.tokenExpiresAt > 0 && (s.tokenExpiresAt <= now + 60 || s.tokenExpiresAt > now + 1860)
        if (s.refreshToken.isBlank() || (s.token.isNotBlank() && !expiring)) return s.token
        val r = HassClient.refreshToken(s.baseUrl, s.refreshToken, s.insecureTls)
        if (r.ok) {
            if (settings !== s) return@withLock settings.token
            val next = s.copy(
                token = r.accessToken,
                refreshToken = r.refreshToken.ifBlank { s.refreshToken },
                tokenExpiresAt = r.expiresAt
            )
            settings = next
            store.save(next)
            next.token
        } else {
            // 刷新被 HA 拒绝（refresh_token 失效或不属于本客户端 client_id）：直接标记令牌无效，提示重新登录
            if (r.code == 401 && settings === s) {
                _connection.value = ConnState(ConnKind.AUTH_FAILED, "令牌无效")
            }
            s.token
        }
    }

    private var lastForceRefreshAt = 0L

    /** 令牌被 HA 拒绝（401 / auth_invalid）时，不管设备时钟怎么判，立刻用 refresh_token 换新令牌。 */
    private suspend fun forceRefreshToken(stale: String): Boolean = tokenMutex.withLock {
        val s = settings
        if (s.refreshToken.isBlank()) return@withLock false
        if (s.token != stale && s.token.isNotBlank()) return@withLock true
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastForceRefreshAt < 10_000L) return@withLock false
        lastForceRefreshAt = nowMs
        val r = HassClient.refreshToken(s.baseUrl, s.refreshToken, s.insecureTls)
        if (r.ok) {
            if (settings === s) {
                val next = s.copy(
                    token = r.accessToken,
                    refreshToken = r.refreshToken.ifBlank { s.refreshToken },
                    tokenExpiresAt = r.expiresAt
                )
                settings = next
                store.save(next)
            }
            true
        } else false
    }

    private suspend fun buildClient(): HassClient? {
        val token = freshToken()
        val s = settings
        if (s.baseUrl.isBlank() || token.isBlank()) return null
        return HassClient(s.baseUrl, token, s.insecureTls)
    }

    /** Refresh short-lived credentials off the UI thread. A changed HA session invalidates the result. */
    suspend fun voiceClient(): HassClient? {
        val before = ws ?: return null
        if (_connection.value.kind != ConnKind.CONNECTED || settings.insecureTls) return null
        val current = buildClient() ?: return null
        return current.takeIf { ws === before && _connection.value.kind == ConnKind.CONNECTED && !it.insecureTls }
    }

    // 首次连上并发现拓竹/扫地机实体时，把对应系统页补到时钟页之前；各只执行一次
    private fun seedPrinterPage(list: List<HassState>) {
        if (store.printerPageSeeded()) return
        if (PrinterInfo.find(list.associateBy { it.entityId }) == null) return
        store.markPrinterPageSeeded()
        val b = _bindings.value
        if (b.pages.any { it.kind == "printer" }) return
        val pages = b.pages.toMutableList()
        val clock = pages.indexOfFirst { it.kind == "clock" }
        pages.add(if (clock >= 0) clock else pages.size, DialPage("printer"))
        updateBindings(b.copy(pages = pages))
    }

    private fun seedVacuumPage(list: List<HassState>) {
        if (store.vacuumPageSeeded()) return
        if (VacuumInfo.find(list.associateBy { it.entityId }) == null) return
        store.markVacuumPageSeeded()
        val b = _bindings.value
        if (b.pages.any { it.kind == "vacuum" }) return
        val pages = b.pages.toMutableList()
        val clock = pages.indexOfFirst { it.kind == "clock" }
        pages.add(if (clock >= 0) clock else pages.size, DialPage("vacuum"))
        updateBindings(b.copy(pages = pages))
    }

    fun updateBindings(b: EntityBindings) {
        _bindings.value = b
        settings = settings.copy(bindings = b)
        store.saveBindings(b)
    }

    private fun connectNow() {
        if (!running) return
        reconnectJob?.cancel()
        watchdog?.cancel()
        _connection.value = ConnState(ConnKind.CONNECTING)
        val epoch = generation.incrementAndGet()
        // 看门狗：网络/线程阻塞导致一次连接卡死时，不能永远停在“连接中”
        watchdog = scope.launch {
            delay(40_000)
            if (running && epoch == generation.get() && _connection.value.kind == ConnKind.CONNECTING) {
                ws?.cancel()
                ws = null
                scheduleReconnect()
            }
        }
        reconnectJob = scope.launch {
            try {
                val c = buildClient()
                if (c == null) {
                    if (epoch == generation.get()) _connection.value = ConnState(ConnKind.NOT_CONFIGURED)
                    return@launch
                }
                if (epoch != generation.get()) return@launch
                client = c
                var active = c
                var res = active.getStates()
                if (epoch != generation.get()) return@launch
                if (res.code == 401 && forceRefreshToken(active.token)) {
                    val refreshed = buildClient()
                    if (refreshed != null) {
                        client = refreshed
                        active = refreshed
                        res = active.getStates()
                    }
                }
                if (epoch != generation.get()) return@launch
                if (res.code == 401) {
                    watchdog?.cancel()
                    watchdog = null
                    _connection.value = ConnState(ConnKind.AUTH_FAILED, "令牌无效")
                    return@launch
                }
                // https with a self-signed / private-CA certificate: trust once and retry.
                if (!res.ok && active.isHttps && !active.insecureTls && HassClient.isCertError(res.error)) {
                    val next = settings.copy(insecureTls = true)
                    settings = next
                    store.save(next)
                    val lenient = HassClient(next.baseUrl, next.token, true)
                    client = lenient
                    active = lenient
                    res = active.getStates()
                    if (epoch != generation.get()) return@launch
                    if (res.code == 401 && forceRefreshToken(active.token)) {
                        val refreshed = buildClient()
                        if (refreshed != null) {
                            client = refreshed
                            active = refreshed
                            res = active.getStates()
                        }
                    }
                    if (epoch != generation.get()) return@launch
                    if (res.code == 401) {
                        watchdog?.cancel()
                        watchdog = null
                        _connection.value = ConnState(ConnKind.AUTH_FAILED, "令牌无效")
                        return@launch
                    }
                }
                val list = res.value
                if (res.ok && list != null) {
                    _states.value = list.associateBy { it.entityId }
                    seedPrinterPage(list)
                    seedVacuumPage(list)
                }
                if (!running || epoch != generation.get()) return@launch
                openSocket(active)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (running && epoch == generation.get()) scheduleReconnect()
            }
        }
    }

    private fun openSocket(c: HassClient) {
        val token = c.token
        val subscription = subId.incrementAndGet()
        ws?.cancel()
        directory = null
        val socket = c.socketClient.newWebSocket(
            Request.Builder().url(c.wsUrl).build(),
            object : WebSocketListener() {
                private var areas: RoomDirectory? = null
                private var refreshRooms: Job? = null
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (webSocket !== ws) return
                    val obj = try {
                        JsonParser.parseString(text).asJsonObject
                    } catch (e: Exception) {
                        return
                    }
                    val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()
                    when (obj.get("type")?.takeIf { it.isJsonPrimitive }?.asString) {
                        "auth_required" -> {
                            val auth = JsonObject().apply {
                                addProperty("type", "auth")
                                addProperty("access_token", token)
                            }
                            webSocket.send(auth.toString())
                        }
                        "auth_ok" -> {
                            val sub = JsonObject().apply {
                                addProperty("id", subscription)
                                addProperty("type", "subscribe_events")
                                addProperty("event_type", "state_changed")
                            }
                            webSocket.send(sub.toString())
                        }
                        "result" -> if (id == subscription) {
                            if (obj.get("success")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) {
                                attempt = 0
                                watchdog?.cancel()
                                watchdog = null
                                _connection.value = ConnState(ConnKind.CONNECTED)
                                refreshStates()
                                val sync = RoomDirectory({ subId.incrementAndGet() }) { message ->
                                    if (ws === webSocket) webSocket.send(message)
                                }
                                areas = sync
                                directory = sync
                                sync.start()
                            } else webSocket.cancel()
                        } else if (id != null) {
                            areas?.accept(id, obj)?.let { next ->
                                if (ws === webSocket && directory === areas) {
                                    groups = areas?.groups.orEmpty()
                                    _rooms.value = next
                                }
                            }
                        }
                        "auth_invalid" -> {
                            if (ws === webSocket) {
                                ws = null
                                webSocket.cancel()
                                scope.launch {
                                    if (forceRefreshToken(token) && running) {
                                        connectNow()
                                    } else if (running) {
                                        _connection.value = ConnState(ConnKind.AUTH_FAILED, "令牌无效")
                                    }
                                }
                            } else webSocket.cancel()
                        }
                        "event" -> when {
                            id == subscription -> handleEvent(obj)
                            id != null && areas?.isChange(id) == true -> {
                                refreshRooms?.cancel()
                                refreshRooms = scope.launch {
                                    delay(500)
                                    if (ws === webSocket && directory === areas) areas?.reload()
                                }
                            }
                        }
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
        watchdog?.cancel()
        watchdog = null
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(backoff)
            if (running) connectNow()
        }
    }

    /** 与当前 image 实体状态戳匹配的已缓存地图字节；没有则返回 null。 */
    fun mapFrame(entityId: String, stamp: String): ByteArray? {
        val f = mapFrames[entityId] ?: return null
        return if (f.stamp == stamp) f.bytes else null
    }

    /** 请求拉取一张新地图（同一 entityId+戳只飞一次；失败后 5 秒内不重试）。 */
    fun requestMap(entityId: String, stamp: String) {
        if (stamp.isBlank()) return
        if (connection.value.kind != ConnKind.CONNECTED) return
        val cached = mapFrames[entityId]
        if (cached != null && cached.stamp == stamp) return
        if (mapBusy.putIfAbsent(entityId, stamp) != null) return
        val now = System.currentTimeMillis()
        val failed = mapFailedAt[entityId] ?: 0L
        if (now - failed < 5000L) {
            mapBusy.remove(entityId, stamp)
            return
        }
        val session = ws
        if (session == null) {
            mapBusy.remove(entityId, stamp)
            return
        }
        scope.launch {
            try {
                val c = buildClient() ?: return@launch
                val res = c.getBytes("/api/image_proxy/$entityId")
                if (session !== ws) return@launch
                if (res.ok && res.value != null) {
                    mapFrames[entityId] = MapFrame(stamp, res.value)
                    mapFailedAt.remove(entityId)
                    _mapVersion.update { it + 1 }
                } else if (!res.ok) {
                    mapFailedAt[entityId] = System.currentTimeMillis()
                }
            } finally {
                mapBusy.remove(entityId, stamp)
            }
        }
    }

    fun refreshLibrary() {
        val areas = directory
        scope.launch {
            if (areas === directory && connection.value.kind == ConnKind.CONNECTED) areas?.reload()
        }
        refreshStates()
    }

    fun refreshStates() {
        val socket = ws ?: return
        scope.launch {
            val before = _states.value
            val c = buildClient() ?: return@launch
            client = c
            var res = c.getStates()
            if (socket !== ws) return@launch
            if (res.code == 401) {
                if (!forceRefreshToken(c.token)) {
                    _connection.value = ConnState(ConnKind.AUTH_FAILED, "令牌无效")
                    return@launch
                }
                val c2 = buildClient() ?: return@launch
                client = c2
                res = c2.getStates()
                if (socket !== ws) return@launch
                if (res.code == 401) {
                    _connection.value = ConnState(ConnKind.AUTH_FAILED, "令牌无效")
                    return@launch
                }
            }
            val values = res.value
            if (res.ok && values != null) {
                val fresh = values.associateBy { it.entityId }
                _states.update { live ->
                    if (socket !== ws) live else fresh.toMutableMap().apply {
                        // Preserve events (including deletions) received while REST was in flight.
                        for ((id, value) in live) if (before[id] !== value) put(id, value)
                        for (id in before.keys) if (id !in live) remove(id)
                    }
                }
            }
        }
    }

    /**
     * Fire a service call. Errors surface as toast events; a 401 flips the connection state.
     */
    fun callService(domain: String, service: String, entityId: String? = null, extra: Map<String, Any?> = emptyMap()) {
        if (entityId != null && domain != "scene" && !DeviceCatalog.available(_states.value[entityId])) {
            _events.tryEmit("设备不可用")
            return
        }
        val session = ws
        scope.launch {
            if (session == null || session !== ws || connection.value.kind != ConnKind.CONNECTED) {
                _events.tryEmit("连接尚未就绪")
                return@launch
            }
            val c = buildClient()
            if (c == null) {
                _events.tryEmit("未配置 Home Assistant 连接")
                return@launch
            }
            client = c
            val data = LinkedHashMap<String, Any?>()
            if (entityId != null) data["entity_id"] = entityId
            data.putAll(extra)
            if (session !== ws || connection.value.kind != ConnKind.CONNECTED) return@launch
            if (entityId != null && domain != "scene" && !DeviceCatalog.available(_states.value[entityId])) {
                _events.tryEmit("设备已离线")
                return@launch
            }
            val res = c.callService(domain, service, data)
            if (session !== ws) return@launch
            when {
                !res.ok -> {
                    if (res.code == 401) {
                        val c2 = if (forceRefreshToken(c.token)) buildClient() else null
                        val retry = if (c2 != null) {
                            client = c2
                            c2.callService(domain, service, data)
                        } else null
                        if (session !== ws) return@launch
                        if (retry != null && retry.ok) {
                            if (_connection.value.kind != ConnKind.CONNECTED) refreshStates()
                        } else {
                            _connection.value = ConnState(ConnKind.AUTH_FAILED, "令牌无效")
                            _events.tryEmit(retry?.error ?: "令牌无效")
                        }
                    } else {
                        _events.tryEmit(res.error ?: "操作失败")
                    }
                }
                _connection.value.kind != ConnKind.CONNECTED -> refreshStates()
            }
        }
    }
}
