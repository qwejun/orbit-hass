import android.content.Context
import com.orbit.hass.data.*
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    try {
        val repo = HassRepository(Context())
        fun until(label: String, test: () -> Boolean) {
            val end = System.nanoTime() + 12_000_000_000L
            while (!test()) {
                check(System.nanoTime() < end) { "Timeout: $label, connection = ${repo.connection.value.kind}" }
                Thread.sleep(20)
            }
        }
        val id = "light.sample"
        repo.saveSettings("http://127.0.0.1:" + args.single().toInt(), "synthetic", EntityBindings())
        repo.start()
        until("room snapshot") { repo.rooms.value[id]?.name == "客厅" }
        check(repo.rooms.value["fan.override"]?.name == "书房")
        check("sensor.free" !in repo.rooms.value)
        check(repo.groups[id]?.toSet() == setOf(id, "fan.override"))
        check("sensor.free" !in repo.groups)
        until("changed state") { repo.states.value[id]?.state == "on" }
        until("room rename") { repo.rooms.value[id]?.name == "大厅" }
        check(repo.states.value[id]?.state == "on") { "Stale REST overwrote live state" }
        check(repo.states.value["sensor.old"] == null)
        repo.callService("media_player", "media_play_pause", "media_player.offline")
        repo.callService("light", "turn_off", id)
        until("disconnect") { repo.connection.value.kind == ConnKind.OFFLINE }
        repo.callService("light", "turn_on", id)
        until("reconnect without registry permission") {
            repo.connection.value.kind == ConnKind.CONNECTED && repo.rooms.value.isEmpty() &&
                repo.states.value[id]?.state == "off"
        }
        check(repo.groups.isEmpty())
        repo.stop()
        println("PASS: real REST + WebSocket loopback, room override/rename, in-flight changes/deletions, offline guard, reconnect, registry denied")
        exitProcess(0)
    } catch (error: Throwable) {
        error.printStackTrace()
        exitProcess(1)
    }
}
