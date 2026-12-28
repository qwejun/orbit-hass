package com.orbit.hass.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString

/**
 * One foreground voice connection, separate from the HA state subscription. All
 * state transitions, frame submissions and callbacks run on the caller's queue.
 * Only HA's wake_word stage may hand audio to STT; no local service dispatch.
 */
class AssistSession(
    private val client: HassClient,
    private val speech: Boolean,
    private val post: (() -> Unit) -> Unit,
    private val notify: (Signal) -> Unit
) {
    sealed class Signal {
        data class Ready(val keyword: String) : Signal()
        object Checking : Signal()
        object Listening : Signal()
        data class Thinking(val transcript: String) : Signal()
        data class Answer(val text: String, val url: String?) : Signal()
        data class Problem(val text: String, val retry: Boolean) : Signal()
    }

    private enum class Phase { AUTH, LIST, IDLE, OPENING, VERIFYING, COMMAND, PROCESSING, ANSWER, CLOSED }
    private var phase = Phase.CLOSED
    private var socket: WebSocket? = null
    private var pipeline = ""
    private var keyword = ""
    private var tts = false
    private val gate = SoundGate()
    private val queued = mutableListOf<ByteArray>()
    private var requestId = 1
    private var handler = -1
    private var woke = false
    private var manual = false
    private var audioBytes = 0
    private var transcript = ""
    private var thinkingShown = false
    private var answer = ""
    private var url: String? = null
    private var conversation: String? = null
    private var lastAnswer = 0L

    fun open() {
        check(socket == null)
        val problem = VoiceEndpoint.problem(client.baseUrl, client.insecureTls)
        if (problem != null) return notify(Signal.Problem(problem, false))
        phase = Phase.AUTH
        val transport = client.socketClient.newBuilder().followRedirects(false).followSslRedirects(false).build()
        socket = transport.newWebSocket(Request.Builder().url(client.wsUrl).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                post {
                    if (socket === webSocket) try {
                        receive(JsonParser.parseString(text).asJsonObject)
                    } catch (_: RuntimeException) {
                        fail("语音协议异常", false)
                    }
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                post { if (socket === webSocket) fail("语音连接中断", true) }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                post { if (socket === webSocket) fail("语音连接断开", true) }
            }
        })
    }

    private fun send(obj: JsonObject) {
        if (socket?.send(obj.toString()) != true) fail("语音网络异常", true)
    }

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }

    private fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun receive(message: JsonObject) {
        when (message.str("type")) {
            "auth_required" -> if (phase == Phase.AUTH) send(JsonObject().apply {
                addProperty("type", "auth")
                addProperty("access_token", client.token)
            })
            "auth_invalid" -> fail("语音认证失败", false)
            "auth_ok" -> if (phase == Phase.AUTH) {
                phase = Phase.LIST
                send(JsonObject().apply {
                    addProperty("id", requestId)
                    addProperty("type", "assist_pipeline/pipeline/list")
                })
            }
            "result" -> {
                if (message.str("id")?.toIntOrNull() != requestId) return
                if (message.str("success") != "true") {
                    if (phase == Phase.LIST) fail("无法读取语音助手", false)
                    else handleError(message.obj("error")?.str("code"))
                } else if (phase == Phase.LIST) configure(message.obj("result"))
            }
            "event" -> if (message.str("id")?.toIntOrNull() == requestId &&
                phase in Phase.OPENING..Phase.PROCESSING) {
                message.obj("event")?.let { event(it.str("type"), it.obj("data") ?: JsonObject()) }
            }
        }
    }

    private fun configure(result: JsonObject?) {
        pipeline = result?.str("preferred_pipeline") ?: return fail("请设首选语音助手", false)
        val config = result.getAsJsonArray("pipelines")?.firstOrNull {
            it.isJsonObject && it.asJsonObject.str("id") == pipeline
        }?.asJsonObject ?: return fail("未找到首选助手", false)
        if (config.str("wake_word_entity") == null) return fail("请在HA设唤醒词", false)
        if (config.str("stt_engine") == null) return fail("请配置语音识别", false)
        keyword = config.str("wake_word_id")?.replace('_',' ')?.take(50) ?: "等待唤醒"
        tts = speech && config.str("tts_engine") != null
        ready()
    }

    private fun ready(waitForQuiet: Boolean = false) {
        phase = Phase.IDLE
        gate.clear(waitForQuiet)
        queued.clear()
        handler = -1
        woke = false
        manual = false
        transcript = ""
        thinkingShown = false
        answer = ""
        url = null
        audioBytes = 0
        notify(Signal.Ready(keyword))
    }

    fun resumeAfterAnswer() {
        if (phase == Phase.ANSWER) ready()
    }

    /**
     * Tap-to-talk: skip the wake word and let HA listen for a command right away.
     * Returns false when a turn is already in progress.
     */
    fun startListening(): Boolean {
        if (phase != Phase.IDLE && phase != Phase.OPENING && phase != Phase.VERIFYING) return false
        if (phase != Phase.IDLE) {
            // Drop the in-flight wake word run; its events carry the old id and are ignored.
            val old = requestId
            send(JsonObject().apply {
                addProperty("type", "unsubscribe_events")
                addProperty("id", ++requestId)
                addProperty("subscription", old)
            })
        }
        gate.clear()
        queued.clear()
        handler = -1
        woke = true
        manual = true
        transcript = ""
        thinkingShown = false
        answer = ""
        url = null
        audioBytes = 0
        phase = Phase.OPENING
        notify(Signal.Listening)
        send(JsonObject().apply {
            addProperty("id", ++requestId)
            addProperty("type", "assist_pipeline/run")
            addProperty("pipeline", pipeline)
            addProperty("start_stage", "stt")
            addProperty("end_stage", if (tts) "tts" else "intent")
            addProperty("timeout", 60)
            if (System.nanoTime() - lastAnswer in 1L..60_000_000_000L)
                conversation?.let { addProperty("conversation_id", it) }
            add("input", JsonObject().apply {
                addProperty("sample_rate", 16000)
                addProperty("timeout", 3)
            })
        })
        return true
    }

    fun accept(pcm: ByteArray) {
        if (pcm.size != 1600) return
        when (phase) {
            Phase.IDLE -> if (gate.accept(pcm)) {
                queued.addAll(gate.take())
                phase = Phase.OPENING
                notify(Signal.Checking)
                send(JsonObject().apply {
                    addProperty("id", ++requestId)
                    addProperty("type", "assist_pipeline/run")
                    addProperty("pipeline", pipeline)
                    addProperty("start_stage", "wake_word")
                    addProperty("end_stage", if (tts) "tts" else "intent")
                    addProperty("timeout", 60)
                    if (System.nanoTime() - lastAnswer in 1L..60_000_000_000L)
                        conversation?.let { addProperty("conversation_id", it) }
                    add("input", JsonObject().apply {
                        addProperty("sample_rate", 16000)
                        addProperty("timeout", 3)
                    })
                })
            }
            Phase.OPENING -> {
                if (queued.size >= 60) return fail("语音连接过慢", true)
                queued.add(pcm)
            }
            Phase.VERIFYING, Phase.COMMAND -> {
                // Never stream an unbounded room recording, even if a TV keeps speaking.
                val maxBytes = if (phase == Phase.COMMAND) 16 * 32000 else 8 * 32000
                if (audioBytes >= maxBytes) {
                    if (phase == Phase.VERIFYING) {
                        abortUnmatched()
                    } else {
                        binary(ByteArray(0))
                        if (phase == Phase.COMMAND) processing()
                    }
                } else binary(pcm)
            }
            else -> Unit
        }
    }

    private fun binary(pcm: ByteArray) {
        val ws = socket ?: return
        if (handler !in 0..255 || ws.queueSize() > 64000 ||
            !ws.send((byteArrayOf(handler.toByte()) + pcm).toByteString())) {
            fail("语音上传中断", true)
            return
        }
        audioBytes += pcm.size
    }

    private fun flushQueued() {
        val pending = queued.toList()
        queued.clear()
        for (frame in pending) {
            if (socket == null) break
            binary(frame)
        }
    }

    private fun abortUnmatched() {
        val old = requestId
        send(JsonObject().apply {
            addProperty("type", "unsubscribe_events")
            addProperty("id", ++requestId)
            addProperty("subscription", old)
        })
        if (socket != null) ready(true)
    }

    private fun processing() {
        phase = Phase.PROCESSING
        if (thinkingShown) return
        thinkingShown = true
        notify(Signal.Thinking(transcript))
    }

    private fun event(type: String?, data: JsonObject) {
        when (type) {
            "run-start" -> if (phase == Phase.OPENING) {
                handler = data.obj("runner_data")?.str("stt_binary_handler_id")?.toIntOrNull()
                    ?.takeIf { it in 0..255 } ?: return fail("语音通道不可用", false)
            }
            "wake_word-start" -> if (phase == Phase.OPENING && handler >= 0) {
                phase = Phase.VERIFYING
                flushQueued()
            }
            "wake_word-end" -> if (phase == Phase.VERIFYING) {
                val detected = data.obj("wake_word_output")?.str("wake_word_id")
                if (detected == null) {
                    ready(true)
                    return
                }
                woke = true
                phase = Phase.COMMAND
                audioBytes = 0
                notify(Signal.Listening)
            }
            "stt-start" -> if (woke) {
                // Tap-to-talk runs start at the STT stage and never emit wake_word-start.
                if (phase == Phase.OPENING && handler >= 0) {
                    phase = Phase.COMMAND
                    audioBytes = 0
                    flushQueued()
                }
            } else fail("唤醒验证失败", false)
            "stt-vad-end" -> if (phase == Phase.COMMAND) {
                // 语音结束时通知 HA 音频流已结束；HA 在一直没人说话时 15 秒后也会发这个事件（timestamp=15000），
                // 那种情况直接当作没听清并取消本次运行，不把整段静音送去识别（避免识别出幻觉文字后误触发设备）
                val endAt = data.str("timestamp")?.toLongOrNull() ?: 0L
                if (endAt in 1L..14999L) {
                    binary(ByteArray(0))
                    processing()
                } else {
                    val old = requestId
                    send(JsonObject().apply {
                        addProperty("type", "unsubscribe_events")
                        addProperty("id", ++requestId)
                        addProperty("subscription", old)
                    })
                    answer = if (manual) "没听清，请再说一次" else "没听清，请重新唤醒"
                    finish()
                }
            }
            "stt-end" -> if (woke) {
                transcript = data.obj("stt_output")?.str("text")?.take(360).orEmpty()
                if (transcript.isNotBlank()) processing() else phase = Phase.PROCESSING
            }
            "intent-start" -> if (woke) processing()
            "intent-end" -> if (woke) {
                val output = data.obj("intent_output")
                answer = output?.obj("response")?.obj("speech")?.obj("plain")?.str("speech")?.take(600).orEmpty()
                conversation = output?.str("conversation_id")
                lastAnswer = System.nanoTime()
            }
            "tts-end" -> if (woke && tts) url = data.obj("tts_output")?.str("url")
            "error" -> handleError(data.str("code"))
            "run-end" -> if (woke) finish() else ready(true)
        }
    }

    private fun finish() {
        phase = Phase.ANSWER
        notify(Signal.Answer(answer.ifBlank { "没有收到文字回复" }, url))
    }

    private fun handleError(code: String?) {
        if (phase == Phase.IDLE || phase == Phase.ANSWER) return
        when (code) {
            "wake-word-timeout", "duplicate_wake_up_detected" -> ready(true)
            "wake-engine-missing", "wake-provider-missing" -> fail("唤醒引擎不可用", false)
            "stt-provider-missing", "stt-provider-unsupported-metadata" -> fail("请检查语音识别", false)
            "stt-no-text-recognized" -> if (woke) {
                answer = if (manual) "没听清，请再说一次" else "没听清，请重新唤醒"
                finish()
            } else ready(true)
            "tts-not-supported", "tts-failed", "tts-provider-missing" -> {
                tts = false
                if (woke && answer.isNotBlank()) finish() else if (!woke) ready() else fail("语音播报失败", false)
            }
            "intent-agent-not-found", "intent-not-supported" -> fail("请检查对话助手", false)
            "timeout", "wake-stream-failed", "stt-stream-failed" -> fail("语音暂时中断", true)
            else -> fail("语音处理失败", false)
        }
    }

    private fun fail(message: String, retry: Boolean) {
        close()
        notify(Signal.Problem(message, retry))
    }

    fun close() {
        val old = socket
        socket = null
        phase = Phase.CLOSED
        gate.clear()
        queued.clear()
        conversation = null
        transcript = ""
        answer = ""
        url = null
        old?.cancel()
    }
}
