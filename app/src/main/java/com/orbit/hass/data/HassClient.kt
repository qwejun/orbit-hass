package com.orbit.hass.data

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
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
    val state: String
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
        private val strictHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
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
                        val list = states.value?.map { ProbeState(it.entityId, it.friendlyName, it.domain, it.state) } ?: emptyList()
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
