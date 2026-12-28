package com.orbit.hass.data

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class ApiResult<T>(
    val ok: Boolean,
    val value: T? = null,
    val error: String? = null,
    val code: Int = 0
)

data class ProbeState(
    val entityId: String,
    val name: String,
    val domain: String,
    val state: String,
    val functions: List<DialFunction> = emptyList(),
    // 天气实体带当前温度；传感器带 device_class，供网页端选择与待机预览
    val temperature: Double? = null,
    val deviceClass: String? = null
)

data class LoginResult(
    val ok: Boolean,
    val baseUrl: String = "",
    val insecureTls: Boolean = false,
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAt: Long = 0L,
    val error: String? = null,
    val code: Int = 0
)

data class ProbeResult(
    val ok: Boolean,
    val resolvedUrl: String = "",
    val insecureTls: Boolean = false,
    val version: String = "",
    val error: String? = null,
    val code: Int = 0,
    val states: List<ProbeState> = emptyList()
)

/**
 * Thin Home Assistant REST + WebSocket helper.
 * Supports both http:// (ws://) and https:// (wss://); an optional insecure OkHttp client lets
 * self-signed / private-CA certificates through when the user (or probe fallback) opts in.
 * Blocking REST methods must be called from an IO dispatcher.
 */
class HassClient(rawBaseUrl: String, val token: String, val insecureTls: Boolean = false) {
    val baseUrl: String = normalizeBase(rawBaseUrl)
    val isHttps: Boolean = baseUrl.startsWith("https://", ignoreCase = true)
    val wsUrl: String = buildWsUrl(baseUrl)

    private val http: OkHttpClient get() = if (insecureTls) insecureHttp else strictHttp

    /** Client that must be used for the websocket so https/wss uses the same TLS policy. */
    val socketClient: OkHttpClient get() = http

    fun getStates(): ApiResult<List<HassState>> {
        val req = Request.Builder()
            .url("$baseUrl/api/states")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        return execute(req) { body ->
            val arr = JsonParser.parseString(body).asJsonArray
            arr.map { HassState.fromJson(it.asJsonObject) }
        }
    }

    fun getConfig(): ApiResult<String> {
        val req = Request.Builder()
            .url("$baseUrl/api/config")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                when {
                    resp.code == 401 -> ApiResult(false, error = "令牌无效", code = 401)
                    resp.isSuccessful -> {
                        val ver = try {
                            JsonParser.parseString(body).asJsonObject.get("version")?.takeIf { it.isJsonPrimitive }?.asString
                        } catch (e: Exception) {
                            null
                        } ?: "OK"
                        ApiResult(true, value = "Home Assistant $ver")
                    }
                    else -> ApiResult(false, error = "HTTP ${resp.code}", code = resp.code)
                }
            }
        } catch (e: Exception) {
            ApiResult(false, error = friendlyIo(e))
        }
    }

    /** 下载二进制资源（如 /api/image_proxy/<entity_id> 的地图 PNG）。 */
    fun getBytes(path: String): ApiResult<ByteArray> {
        val req = Request.Builder()
            .url("$baseUrl$path")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                when {
                    resp.code == 401 -> ApiResult(false, error = "令牌无效", code = 401)
                    resp.isSuccessful -> {
                        val bytes = resp.body?.bytes()
                        if (bytes == null || bytes.isEmpty()) ApiResult(false, error = "空响应")
                        else ApiResult(true, value = bytes)
                    }
                    else -> ApiResult(false, error = "HTTP ${resp.code}", code = resp.code)
                }
            }
        } catch (e: Exception) {
            ApiResult(false, error = friendlyIo(e))
        }
    }

    fun callService(domain: String, service: String, data: Map<String, Any?>): ApiResult<Unit> {
        val req = Request.Builder()
            .url("$baseUrl/api/services/$domain/$service")
            .header("Authorization", "Bearer $token")
            .post(Gson().toJson(data).toRequestBody(JSON))
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                when {
                    resp.code == 401 -> ApiResult(false, error = "令牌无效", code = 401)
                    resp.isSuccessful -> ApiResult(true, value = Unit)
                    resp.code == 400 -> {
                        val msg = try {
                            JsonParser.parseString(body).asJsonObject.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                        } catch (e: Exception) {
                            null
                        }
                        ApiResult(false, error = "HA 拒绝请求：${msg ?: "参数错误"}", code = 400)
                    }
                    else -> ApiResult(false, error = "HTTP ${resp.code}", code = resp.code)
                }
            }
        } catch (e: Exception) {
            ApiResult(false, error = friendlyIo(e))
        }
    }

    private fun <T> execute(req: Request, parse: (String) -> T): ApiResult<T> {
        return try {
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                when {
                    resp.code == 401 -> ApiResult(false, error = "令牌无效", code = 401)
                    resp.isSuccessful -> ApiResult(true, value = parse(body))
                    else -> ApiResult(false, error = "HTTP ${resp.code}", code = resp.code)
                }
            }
        } catch (e: Exception) {
            ApiResult(false, error = friendlyIo(e))
        }
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val HTTPS_PORTS = setOf("443", "8443", "9443")

        private val trustAllManager: X509TrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        // Strict client: used for http:// and for https:// with a publicly trusted certificate.
        // OrbitTrust adds the bundled ISRG Root X1 so Let's Encrypt endpoints work on Android 5.1.
        private val strictHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .sslSocketFactory(OrbitTrust.socketFactory, OrbitTrust.trustManager)
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }

        // Lenient TLS client: used only for self-signed / private-CA HTTPS endpoints.
        private val insecureHttp: OkHttpClient by lazy {
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf<TrustManager>(trustAllManager), SecureRandom())
            val sf: SSLSocketFactory = ctx.socketFactory
            OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .sslSocketFactory(sf, trustAllManager)
                .hostnameVerifier { _, _ -> true }
                .build()
        }

        fun normalizeBase(raw: String): String {
            var s = raw.trim()
            if (!s.startsWith("http://", ignoreCase = true) && !s.startsWith("https://", ignoreCase = true)) {
                s = "http://$s"
            }
            return s.trimEnd('/')
        }

        private fun buildWsUrl(base: String): String {
            val scheme = if (base.startsWith("https://", ignoreCase = true)) "wss://" else "ws://"
            val rest = base.substringAfter("://")
            return "$scheme$rest/api/websocket"
        }

        /** True when the message came from the TLS layer (usually an untrusted certificate). */
        fun isCertError(msg: String?): Boolean = msg?.contains("证书") == true

        private fun looksLikeHttps(raw: String): Boolean {
            val rest = raw.substringAfter("://").substringBefore('/')
            val hostPort = rest.substringBefore('@')
            if (!hostPort.contains(':')) return false
            val port = hostPort.substringAfterLast(':')
            return port in HTTPS_PORTS
        }

        /**
         * Probe an address that may be typed as "host:8123", "http://host:8123" or "https://host".
         * - No scheme -> try http then https (https first for 443/8443/9443).
         * - Scheme given -> only that scheme.
         * - https with an untrusted certificate -> retry once with the lenient TLS client.
         * Returns the resolved base URL, TLS mode, version and entity list for the config UI.
         */
        fun probe(raw: String, token: String): ProbeResult {
            val input = raw.trim()
            if (input.isBlank()) return ProbeResult(false, error = "请填写地址")
            if (token.isBlank()) return ProbeResult(false, error = "请填写令牌", code = 401)

            val hasScheme = input.startsWith("http://", ignoreCase = true) || input.startsWith("https://", ignoreCase = true)
            val schemes: List<String> = when {
                hasScheme -> listOf("")
                looksLikeHttps(input) -> listOf("https://", "http://")
                else -> listOf("http://", "https://")
            }

            var last: ProbeResult? = null
            for (scheme in schemes) {
                val base = normalizeBase(if (hasScheme) input else scheme + input)
                var insecure = false
                while (true) {
                    val c = HassClient(base, token, insecure)
                    val cfg = c.getConfig()
                    if (cfg.ok) {
                        val states = c.getStates()
                        val list = states.value?.map {
                            ProbeState(
                                it.entityId, it.friendlyName, it.domain, it.state, DeviceFunctions.options(it),
                                temperature = if (it.domain == "weather") it.attrNumber("temperature") else null,
                                deviceClass = it.attrString("device_class")
                            )
                        } ?: emptyList()
                        return ProbeResult(
                            ok = true,
                            resolvedUrl = base,
                            insecureTls = insecure,
                            version = cfg.value ?: "",
                            states = list
                        )
                    }
                    val err = cfg.error ?: "连接失败"
                    last = ProbeResult(false, resolvedUrl = base, insecureTls = insecure, error = err, code = cfg.code)
                    if (cfg.code == 401) return last
                    // https + certificate problem while strict -> retry with lenient TLS
                    if (!insecure && c.isHttps && isCertError(err)) {
                        insecure = true
                        continue
                    }
                    break
                }
            }
            return last ?: ProbeResult(false, error = "连接失败")
        }

        private val CLIENT_ID = "http://orbit.local/"

        /** HA 账号密码登录：login_flow 两步 + authorization_code 换 access/refresh token。 */
        fun login(rawUrl: String, username: String, password: String): LoginResult {
            val input = rawUrl.trim()
            if (input.isBlank()) return LoginResult(false, error = "请填写地址")
            if (username.isBlank() || password.isBlank()) return LoginResult(false, error = "请填写账号和密码")
            val hasScheme = input.startsWith("http://", ignoreCase = true) || input.startsWith("https://", ignoreCase = true)
            val schemes: List<String> = when {
                hasScheme -> listOf("")
                looksLikeHttps(input) -> listOf("https://", "http://")
                else -> listOf("http://", "https://")
            }
            var last = LoginResult(false, error = "连接失败")
            for (scheme in schemes) {
                val base = normalizeBase(if (hasScheme) input else scheme + input)
                var insecure = false
                while (true) {
                    val r = loginAt(base, insecure, username.trim(), password)
                    if (r.ok) return r
                    last = r
                    // 账号/密码/两步验证这类业务错误不再换协议重试
                    if (r.code == 400 || r.code == 401) return r
                    if (!insecure && base.startsWith("https://", ignoreCase = true) && isCertError(r.error)) {
                        insecure = true
                        continue
                    }
                    break
                }
            }
            return last
        }

        private fun loginAt(base: String, insecure: Boolean, username: String, password: String): LoginResult {
            val hc = if (insecure) insecureHttp else strictHttp
            try {
                val initBody = JsonObject().apply {
                    addProperty("client_id", CLIENT_ID)
                    add("handler", com.google.gson.JsonArray().apply {
                        add("homeassistant")
                        add(com.google.gson.JsonNull.INSTANCE)
                    })
                    addProperty("redirect_uri", CLIENT_ID)
                }.toString().toRequestBody(JSON)
                val initReq = Request.Builder().url("$base/auth/login_flow").post(initBody).build()
                val flowId = hc.newCall(initReq).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) return LoginResult(false, base, insecure, error = "HTTP ${resp.code}", code = resp.code)
                    try {
                        JsonParser.parseString(body).asJsonObject.get("flow_id")?.takeIf { it.isJsonPrimitive }?.asString
                    } catch (e: Exception) {
                        null
                    } ?: return LoginResult(false, base, insecure, error = "登录接口异常")
                }

                val stepBody = JsonObject().apply {
                    addProperty("client_id", CLIENT_ID)
                    addProperty("username", username)
                    addProperty("password", password)
                }.toString().toRequestBody(JSON)
                val stepReq = Request.Builder().url("$base/auth/login_flow/$flowId").post(stepBody).build()
                val code = hc.newCall(stepReq).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    val obj = try {
                        JsonParser.parseString(body).asJsonObject
                    } catch (e: Exception) {
                        null
                    } ?: return LoginResult(false, base, insecure, error = "HTTP ${resp.code}", code = resp.code)
                    val type = obj.get("type")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                    if (type != "create_entry") {
                        val step = obj.get("step_id")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                        var err = ""
                        try {
                            val eo = obj.get("errors")?.takeIf { it.isJsonObject }?.asJsonObject
                            err = eo?.entrySet()?.firstOrNull()?.value?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                        } catch (_: Exception) {
                        }
                        val msg = when {
                            step == "mfa" || err.contains("mfa") -> "该账号开启了两步验证，请改用长期访问令牌"
                            err.startsWith("invalid_auth") || err == "invalid_auth" -> "账号或密码错误"
                            else -> "登录失败（${err.ifBlank { step.ifBlank { type.ifBlank { "未知错误" } } }}）"
                        }
                        return LoginResult(false, base, insecure, error = msg, code = 401)
                    }
                    obj.get("result")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: return LoginResult(false, base, insecure, error = "登录未返回授权码")
                }

                val tokenReq = Request.Builder()
                    .url("$base/auth/token")
                    .post(
                        FormBody.Builder()
                            .add("grant_type", "authorization_code")
                            .add("code", code)
                            .add("client_id", CLIENT_ID)
                            .build()
                    )
                    .build()
                return hc.newCall(tokenReq).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return LoginResult(false, base, insecure, error = "换取令牌失败（HTTP ${resp.code}）", code = if (resp.code == 400) 400 else 0)
                    }
                    parseTokenResponse(body, base, insecure)
                }
            } catch (e: Exception) {
                return LoginResult(false, base, insecure, error = friendlyIo(e))
            }
        }

        /** 用 refresh_token 换新的 access_token（HA 默认 access_token 30 分钟过期）。 */
        fun refreshToken(rawBase: String, refreshToken: String, insecure: Boolean): LoginResult {
            val base = normalizeBase(rawBase)
            if (base.isBlank() || refreshToken.isBlank()) return LoginResult(false, base, insecure, error = "缺少刷新令牌")
            val hc = if (insecure) insecureHttp else strictHttp
            try {
                val req = Request.Builder()
                    .url("$base/auth/token")
                    .post(
                        FormBody.Builder()
                            .add("grant_type", "refresh_token")
                            .add("refresh_token", refreshToken)
                            .add("client_id", CLIENT_ID)
                            .build()
                    )
                    .build()
                return hc.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return LoginResult(
                            false, base, insecure,
                            error = if (resp.code == 400) "登录已失效，请重新登录" else "刷新令牌失败（HTTP ${resp.code}）",
                            code = if (resp.code == 400) 401 else resp.code
                        )
                    }
                    parseTokenResponse(body, base, insecure)
                }
            } catch (e: Exception) {
                return LoginResult(false, base, insecure, error = friendlyIo(e))
            }
        }

        private fun parseTokenResponse(body: String, base: String, insecure: Boolean): LoginResult {
            return try {
                val o = JsonParser.parseString(body).asJsonObject
                val at = o.get("access_token")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                if (at.isBlank()) return LoginResult(false, base, insecure, error = "令牌响应缺 access_token")
                val rt = o.get("refresh_token")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val expIn = o.get("expires_in")?.takeIf { it.isJsonPrimitive }?.asLong ?: 1800L
                LoginResult(
                    ok = true,
                    baseUrl = base,
                    insecureTls = insecure,
                    accessToken = at,
                    refreshToken = rt,
                    expiresAt = System.currentTimeMillis() / 1000 + expIn
                )
            } catch (e: Exception) {
                LoginResult(false, base, insecure, error = "令牌响应解析失败")
            }
        }

        public fun friendlyIo(e: Exception): String = when (e) {
            is UnknownHostException -> "无法解析主机名"
            is ConnectException -> "连接被拒绝"
            is SocketTimeoutException -> "连接超时"
            is SSLException -> "HTTPS 证书不受信任"
            is IOException -> {
                val m = e.message ?: "网络错误"
                if (m.contains("Trust anchor", ignoreCase = true) || m.contains("certification path", ignoreCase = true) ||
                    m.contains("CertPathValidator", ignoreCase = true) || m.contains("Hostname", ignoreCase = true)
                ) "HTTPS 证书不受信任" else m
            }
            else -> e.message ?: "请求失败"
        }
    }
}
