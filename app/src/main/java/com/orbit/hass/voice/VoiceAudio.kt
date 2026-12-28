package com.orbit.hass.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.sqrt

/** Main-thread API. Each callback is checked against the current session on the main thread. */
class VoiceAudio(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val recorderLock = Any()
    @Volatile private var capture: Capture? = null
    private var playback: Playback? = null

    private class Capture {
        @Volatile var recorder: AudioRecord? = null
        @Volatile var lastRead = SystemClock.elapsedRealtime()
        val pending = AtomicInteger()
        lateinit var watchdog: Runnable
    }

    fun listen(onFrame: (ByteArray, Float) -> Unit, onFailure: (String) -> Unit) {
        release()
        val session = Capture()
        capture = session
        fun fail(reason: String) {
            if (capture !== session) return
            stopListening()
            onFailure(reason)
        }
        session.watchdog = object : Runnable {
            override fun run() {
                if (capture !== session) return
                if (SystemClock.elapsedRealtime() - session.lastRead >= 4000) fail("麦克风无响应")
                else main.postDelayed(this, 2000)
            }
        }
        main.postDelayed(session.watchdog, 4000)
        thread(name = "OrbitMic", isDaemon = true) {
            // A new session may be requested before the previous read unblocks.
            synchronized(recorderLock) {
                if (capture !== session) return@thread
                try {
                    record(session, onFrame)
                } catch (_: SecurityException) {
                    main.post { fail("请允许使用麦克风") }
                } catch (_: Exception) {
                    main.post { fail("麦克风不可用，请检查权限或占用") }
                } finally {
                    session.recorder?.let { audio ->
                        session.recorder = null
                        runCatching { audio.stop() }
                        runCatching { audio.release() }
                    }
                }
            }
        }
    }

    private fun record(session: Capture, onFrame: (ByteArray, Float) -> Unit) {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(RATE, channel, encoding)
        check(minimum > 0)
        val audio = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, channel, encoding,
            maxOf(minimum, SAMPLES * 2 * 4))
        session.recorder = audio
        check(audio.state == AudioRecord.STATE_INITIALIZED)
        if (capture !== session) return
        audio.startRecording()
        check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        val samples = ShortArray(SAMPLES)
        var offset = 0
        while (capture === session) {
            val count = audio.read(samples, offset, samples.size - offset)
            if (capture !== session) return
            check(count > 0)
            offset += count
            if (offset < samples.size) continue
            offset = 0
            session.lastRead = SystemClock.elapsedRealtime()
            // Fail closed instead of queuing an unbounded backlog of private audio.
            check(session.pending.incrementAndGet() <= 10)
            val pcm = ByteArray(SAMPLES * 2)
            var sum = 0L
            for (i in samples.indices) {
                val sample = samples[i].toInt()
                pcm[i * 2] = sample.toByte()
                pcm[i * 2 + 1] = (sample shr 8).toByte()
                sum += sample.toLong() * sample
            }
            val level = (sqrt(sum.toDouble() / SAMPLES) / 32768).toFloat()
            main.post {
                session.pending.decrementAndGet()
                if (capture === session) onFrame(pcm, level)
            }
        }
    }

    fun stopListening() {
        val old = capture ?: return
        capture = null
        main.removeCallbacks(old.watchdog)
        // Interrupt a blocking read. Only the recording thread releases the native handle.
        runCatching { old.recorder?.stop() }
    }

    private class Playback(val call: Call) {
        var player: MediaPlayer? = null
        lateinit var timeout: Runnable
    }

    fun speak(baseUrl: String, url: String, done: (Boolean) -> Unit) {
        release()
        val target = ttsUrl(baseUrl, url) ?: return done(false)
        val job = Playback(http.newCall(Request.Builder().url(target).build()))
        playback = job
        fun finish(success: Boolean) {
            if (playback !== job) return
            stopPlayback()
            done(success)
        }
        job.timeout = Runnable { finish(false) }
        main.postDelayed(job.timeout, 60_000)
        thread(name = "OrbitTTS", isDaemon = true) {
            try {
                val source = download(job.call)
                main.post {
                    source.use {
                        if (playback !== job) return@post
                        try {
                            val player = MediaPlayer()
                            job.player = player
                            player.setAudioAttributes(AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                            player.setOnPreparedListener {
                                if (playback === job) runCatching { it.start() }.onFailure { finish(false) }
                            }
                            player.setOnCompletionListener { finish(true) }
                            player.setOnErrorListener { _, _, _ -> finish(false); true }
                            player.setDataSource(source.fd, 0L, source.length())
                            player.prepareAsync()
                        } catch (_: Exception) {
                            finish(false)
                        }
                    }
                }
            } catch (_: Exception) {
                main.post { finish(false) }
            }
        }
    }

    // API 22 MediaPlayer requires a seekable descriptor. Unlink the empty private file
    // before putting any TTS bytes into it. Microphone samples never enter this path.
    private fun download(call: Call): RandomAccessFile {
        val file = File.createTempFile("orbit-tts", null, context.cacheDir)
        val source = RandomAccessFile(file, "rw")
        try {
            check(file.delete())
            call.execute().use { response ->
                check(response.code == 200)
                val body = checkNotNull(response.body)
                check(body.contentLength() <= MAX_BYTES)
                val input = body.byteStream()
                val chunk = ByteArray(8192)
                var size = 0
                while (true) {
                    val count = input.read(chunk)
                    if (count < 0) break
                    size += count
                    check(size <= MAX_BYTES)
                    source.write(chunk, 0, count)
                }
                check(size > 0)
            }
            source.seek(0)
            return source
        } catch (e: Exception) {
            source.close()
            throw e
        }
    }

    private fun stopPlayback() {
        val old = playback ?: return
        playback = null
        main.removeCallbacks(old.timeout)
        old.call.cancel()
        old.player?.release()
    }

    fun release() {
        stopListening()
        stopPlayback()
    }

    companion object {
        private const val RATE = 16_000
        private const val SAMPLES = RATE / 20 // 50 ms, 1600 bytes
        private const val MAX_BYTES = 4 * 1024 * 1024
        private val http by lazy {
            OkHttpClient.Builder()
                .sslSocketFactory(com.orbit.hass.data.OrbitTrust.socketFactory, com.orbit.hass.data.OrbitTrust.trustManager)
                .followRedirects(false).followSslRedirects(false)
                .connectTimeout(5, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()
        }

        internal fun ttsUrl(baseUrl: String, raw: String): HttpUrl? {
            val base = baseUrl.toHttpUrlOrNull() ?: return null
            val target = base.resolve(raw) ?: return null
            if (target.scheme != base.scheme || target.host != base.host || target.port != base.port ||
                target.username.isNotEmpty() || target.password.isNotEmpty() || target.fragment != null ||
                !target.encodedPath.matches(Regex("/api/tts_proxy/[a-zA-Z0-9._~-]{1,256}"))) return null
            return target
        }
    }
}
