package com.orbit.hass.web

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.orbit.hass.data.EntityBindings
import com.orbit.hass.data.HassClient
import com.orbit.hass.data.HassRepository
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Tiny LAN-only configuration HTTP server.
 *
 * Serves a single-page web form (assets/webconfig.html) so a long HA token can be pasted from a
 * computer instead of typed on the 800x800 panel. Only runs while the settings sheet is open.
 *
 * Routes:
 *   GET  /              -> webconfig.html
 *   GET  /api/info      -> non-secret settings (saved url / bindings / tls flag)
 *   POST /api/probe     -> {url, token} => protocol + TLS probing and entity list
 *   POST /api/config    -> {code, url, token, insecureTls, bindings} => save + reconnect
 */
class WebConfigServer(private val context: Context, private val repo: HassRepository) {

    @Volatile var port: Int = 0
        private set
    @Volatile var pin: String = ""
        private set

    @Volatile private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val main = Handler(Looper.getMainLooper())

    private val htmlCache: String by lazy {
        try {
            context.assets.open("webconfig.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            "<!doctype html><meta charset=\"utf-8\"><h1>Orbit</h1><p>webconfig.html missing</p>"
        }
    }

    @Synchronized
    fun start(): Int {
        if (port > 0 && serverSocket?.isClosed == false) return port
        stop()
        for (p in PORTS) {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress("0.0.0.0", p))
                serverSocket = s
                port = p
                pin = (1000..9999).random().toString()
                acceptThread = thread(isDaemon = true, name = "orbit-web-config") { acceptLoop(s) }
                return p
            } catch (e: Exception) {
                // port busy -> try the next one
            }
        }
        port = 0
        pin = ""
        return 0
    }

    @Synchronized
    fun stop() {
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptThread = null
        port = 0
        pin = ""
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val c = try {
                s.accept()
            } catch (e: Exception) {
                if (s.isClosed) break else continue
            }
            thread(isDaemon = true, name = "orbit-web-conn") {
                try {
                    handle(c)
                } catch (_: Exception) {
                } finally {
                    try {
                        c.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 15000
        val input = socket.getInputStream()
        val out = socket.getOutputStream()
        val reqLine = readLine(input) ?: return
        val parts = reqLine.split(" ")
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        val path = parts[1].substringBefore("?")

        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (len > 0) String(readFully(input, len), Charsets.UTF_8) else ""

        when {
            method == "OPTIONS" -> respond(out, 204, "text/plain", ByteArray(0))
            method == "GET" && (path == "/" || path == "/index.html") ->
                respond(out, 200, "text/html; charset=utf-8", htmlCache.toByteArray(Charsets.UTF_8))
            method == "GET" && path == "/api/info" -> respondJson(out, handleInfo(), 200)
            method == "POST" && path == "/api/probe" -> respondJson(out, handleProbe(body), 200)
            method == "POST" && path == "/api/config" -> respondJson(out, handleConfig(body), 200)
            else -> respondJson(out, error("not found"), 404)
        }
    }

    private fun handleInfo(): JsonObject {
        val s = repo.settings
        val o = JsonObject()
        o.addProperty("ok", true)
        o.addProperty("savedUrl", s.baseUrl)
        o.addProperty("savedRoom", s.bindings.roomName)
        o.addProperty("hasToken", s.token.isNotBlank())
        o.addProperty("insecureTls", s.insecureTls)
        o.add("savedBindings", bindingsToJson(s.bindings))
        return o
    }

    private fun handleProbe(body: String): JsonObject {
        return try {
            val req = JsonParser.parseString(body).asJsonObject
            val url = req.get("url")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val token = req.get("token")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val effectiveToken = if (token.isNotEmpty()) token else {
                // Allow reusing the token already stored on the device when probing from the web page.
                val code = req.get("code")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                if (pin.isNotEmpty() && code == pin) repo.settings.token else ""
            }
            if (url.isEmpty()) return error("请填写地址")
            if (effectiveToken.isEmpty()) return error("请填写令牌")
            val res = HassClient.probe(url, effectiveToken)
            val o = JsonObject()
            o.addProperty("ok", res.ok)
            o.addProperty("resolvedUrl", res.resolvedUrl)
            o.addProperty("insecureTls", res.insecureTls)
            o.addProperty("version", res.version)
            o.addProperty("code", res.code)
            if (res.error != null) o.addProperty("error", res.error)
            val arr = JsonArray()
            res.states.forEach { s ->
                arr.add(JsonObject().apply {
                    addProperty("entityId", s.entityId)
                    addProperty("name", s.name)
                    addProperty("domain", s.domain)
                    addProperty("state", s.state)
                })
            }
            o.add("states", arr)
            o
        } catch (e: Exception) {
            error("请求格式错误")
        }
    }

    private fun handleConfig(body: String): JsonObject {
        return try {
            val req = JsonParser.parseString(body).asJsonObject
            val code = req.get("code")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            if (pin.isEmpty() || code != pin) return error("配对码错误")
            val url = req.get("url")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            var token = req.get("token")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            if (token.isEmpty()) token = repo.settings.token
            if (url.isEmpty()) return error("请填写地址")
            if (token.isEmpty()) return error("请填写令牌")
            val insecure = req.get("insecureTls")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
            val bindings = parseBindings(req.get("bindings")?.takeIf { it.isJsonObject }?.asJsonObject)
            val normalized = HassClient.normalizeBase(url)

            val latch = CountDownLatch(1)
            var saved = false
            var err: String? = null
            main.post {
                try {
                    repo.saveSettings(normalized, token, bindings, insecure)
                    saved = true
                } catch (e: Exception) {
                    err = e.message ?: "保存失败"
                } finally {
                    latch.countDown()
                }
            }
            latch.await(4, TimeUnit.SECONDS)
            if (!saved) return error(err ?: "保存超时")
            JsonObject().apply {
                addProperty("ok", true)
                addProperty("resolvedUrl", normalized)
                addProperty("insecureTls", insecure)
            }
        } catch (e: Exception) {
            error("请求格式错误")
        }
    }

    private fun bindingsToJson(b: EntityBindings): JsonObject {
        val o = JsonObject()
        o.addProperty("roomName", b.roomName)
        o.add("lights", JsonArray().apply { b.lights.forEach { addNullable(this, it) } })
        o.addProperty("climate", b.climate)
        o.addProperty("cover", b.cover)
        o.addProperty("mediaPlayer", b.mediaPlayer)
        o.add("scenes", JsonArray().apply { b.scenes.forEach { addNullable(this, it) } })
        o.addProperty("tempSensor", b.tempSensor)
        o.addProperty("humiditySensor", b.humiditySensor)
        o.addProperty("pm25Sensor", b.pm25Sensor)
        o.addProperty("co2Sensor", b.co2Sensor)
        o.addProperty("luxSensor", b.luxSensor)
        return o
    }

    private fun addNullable(arr: JsonArray, v: String?) {
        if (v == null) arr.add(JsonNull.INSTANCE) else arr.add(v)
    }

    private fun parseBindings(j: JsonObject?): EntityBindings {
        val d = EntityBindings()
        if (j == null) return d
        fun str(k: String): String? {
            val v = j.get(k) ?: return null
            if (!v.isJsonPrimitive) return null
            val s = v.asString
            return if (s.isBlank()) null else s
        }
        fun list(k: String, n: Int): List<String?> {
            val arr = j.get(k)?.takeIf { it.isJsonArray }?.asJsonArray ?: return List(n) { null }
            val out = ArrayList<String?>(n)
            for (i in 0 until n) {
                val e = if (i < arr.size()) arr.get(i) else null
                out.add(if (e != null && e.isJsonPrimitive && e.asString.isNotBlank()) e.asString else null)
            }
            return out
        }
        return EntityBindings(
            roomName = str("roomName") ?: d.roomName,
            lights = list("lights", 4),
            climate = str("climate"),
            cover = str("cover"),
            mediaPlayer = str("mediaPlayer"),
            scenes = list("scenes", 3),
            tempSensor = str("tempSensor"),
            humiditySensor = str("humiditySensor"),
            pm25Sensor = str("pm25Sensor"),
            co2Sensor = str("co2Sensor"),
            luxSensor = str("luxSensor")
        )
    }

    private fun error(msg: String): JsonObject = JsonObject().apply {
        addProperty("ok", false)
        addProperty("error", msg)
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                if (buf.size() == 0) return null
                return String(buf.toByteArray(), Charsets.UTF_8)
            }
            if (b == '\n'.code) {
                var bytes = buf.toByteArray()
                if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                    bytes = bytes.copyOf(bytes.size - 1)
                }
                return String(bytes, Charsets.UTF_8)
            }
            buf.write(b)
        }
    }

    private fun readFully(input: InputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n <= 0) break
            off += n
        }
        return if (off == len) buf else buf.copyOf(off)
    }

    private fun respondJson(out: OutputStream, json: JsonObject, status: Int) {
        respond(out, status, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun respond(out: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"
            204 -> "No Content"
            404 -> "Not Found"
            else -> "OK"
        }
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Headers: Content-Type\r\n" +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    companion object {
        val PORTS = 8765..8785

        /** Non-loopback IPv4 addresses of this device (site-local first, then any other). */
        fun localIps(): List<String> {
            val private = ArrayList<String>()
            val other = ArrayList<String>()
            try {
                for (ni in NetworkInterface.getNetworkInterfaces() ?: return emptyList()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (a in ni.inetAddresses) {
                        if (a is Inet4Address && !a.isLoopbackAddress) {
                            val ip = a.hostAddress ?: continue
                            if (a.isSiteLocalAddress) {
                                if (!private.contains(ip)) private.add(ip)
                            } else if (!other.contains(ip)) {
                                other.add(ip)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
            return private + other
        }
    }
}
