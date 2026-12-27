import com.orbit.hass.data.*
import com.orbit.hass.data.AssistSession.Signal
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Real OkHttp WebSocket with fake HA events and generated PCM. Never opens the microphone. */
fun main(args: Array<String>) {
    try {
        val base = "http://127.0.0.1:" + args.single().toInt()
        val client = HassClient(base, "synthetic")
        for (local in listOf(base,"http://192.168.1.1:8123","http://homeassistant.local","https://example.org"))
            check(VoiceEndpoint.problem(local,false) == null)
        for (remote in listOf("http://public.example","http://192.168.1.1.bad.example","http://172.32.0.1",
            "http://user:pass@127.0.0.1","https://example.org/?token=x"))
            check(VoiceEndpoint.problem(remote,false) != null)
        check(VoiceEndpoint.problem("https://example.org", true) != null)
        val silence = ByteArray(1600)
        val sound = ByteArray(1600) { i -> if (i%2==0) 0 else if (i%4==1) 18 else -18 }
        val gate = SoundGate()
        repeat(600) { check(!gate.accept(silence)) }
        check(!gate.accept(sound) && !gate.accept(silence))
        check(!gate.accept(sound) && gate.accept(sound))
        check(gate.take().size == 10)
        gate.clear(true)
        repeat(5) { check(!gate.accept(sound)) }
        repeat(10) { check(!gate.accept(silence)) }
        println("PASS: endpoint guard, 30s silence, impulse rejection, bounded pre-roll and cooldown")

        val jobs = LinkedBlockingQueue<() -> Unit>()
        val signals = mutableListOf<Signal>()
        fun session(speech: Boolean) = AssistSession(client,speech,{ jobs.add(it) }, { signals.add(it) })
        fun next(): Signal {
            while (signals.isEmpty()) {
                val work = jobs.poll(8, TimeUnit.SECONDS) ?: error("Timed out waiting for HA event")
                work()
            }
            return signals.removeAt(0)
        }
        fun start(s: AssistSession) {
            repeat(15) { s.accept(silence) }
            s.accept(sound)
            check(signals.isEmpty())
            s.accept(sound)
            check(next() == Signal.Checking)
        }
        fun answer(s: AssistSession, tts: Boolean) {
            check(next() == Signal.Listening)
            s.accept(sound)
            check(next() == Signal.Thinking(""))
            check(next() == Signal.Thinking("打开模拟灯"))
            // Processing is half-duplex, so this never goes over the wire.
            repeat(8) { s.accept(sound) }
            val result = next() as Signal.Answer
            check(result.text == "已打开模拟灯")
            check(result.url == if (tts) "/api/tts_proxy/sample.mp3" else null)
            repeat(8) { s.accept(sound) }
            check(signals.isEmpty())
        }
        val s = session(true)
        s.open()
        check(next() == Signal.Ready("ok nabu"))
        start(s)
        check(next() is Signal.Ready) // wake word timeout, no action
        start(s)
        answer(s,true)
        s.resumeAfterAnswer()
        check(next() is Signal.Ready)
        start(s)
        answer(s,true)
        s.close()
        repeat(8) { s.accept(sound) }
        val muted = session(false)
        muted.open()
        check(next() is Signal.Ready)
        start(muted)
        answer(muted,false)
        muted.close()
        val missing = session(true)
        missing.open()
        val failure = next() as Signal.Problem
        check(!failure.retry && failure.text.contains("唤醒词"))
        missing.close()
        val offline = session(true)
        offline.open()
        check(next() is Signal.Ready)
        start(offline)
        check((next() as Signal.Problem).retry)
        offline.close()
        val invalid = session(true)
        invalid.open()
        check(next() is Signal.Ready)
        start(invalid)
        check(!(next() as Signal.Problem).retry)
        invalid.close()
        println("PASS: timeout, actual wake-stage events, conversation, captions, TTS toggle, missing engine, disconnect and malformed handler")
        exitProcess(0)
    } catch (t: Throwable) {
        t.printStackTrace()
        exitProcess(1)
    }
}
