package com.orbit.hass.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Microphone traffic must not inherit the older probe's permissive TLS fallback. */
object VoiceEndpoint {
    fun problem(baseUrl: String, insecureTls: Boolean): String? {
        val url = baseUrl.toHttpUrlOrNull() ?: return "请先连接 HA"
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null)
            return "请检查 HA 地址"
        if (insecureTls) return "请配置可信证书"
        if (url.isHttps) return null
        val host = url.host
        val parts = host.split('.').mapNotNull { it.toIntOrNull() }
        val local = host.endsWith(".local") || host == "localhost" || host == "::1" ||
            (host.contains(':') && (host.startsWith("fd") || host.startsWith("fc"))) ||
            (parts.size == 4 && parts.all { it in 0..255 } && parts.joinToString(".") == host &&
                (parts[0] == 10 || parts[0] == 127 || (parts[0] == 192 && parts[1] == 168) ||
                    (parts[0] == 172 && parts[1] in 16..31)))
        return if (local) null else "外网语音需要 HTTPS"
    }
}
