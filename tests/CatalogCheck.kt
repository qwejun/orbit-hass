import com.orbit.hass.data.*
import com.google.gson.JsonParser

fun main() {
    fun device(domain: String, state: String, attrs: String = "{}") =
        HassState("$domain.sample", state, JsonParser.parseString(attrs).asJsonObject)
    fun actions(domain: String, state: String, attrs: String = "{}") =
        DeviceCatalog.actions(device(domain, state, attrs))

    for (w in listOf(399, 800, 801)) for (step in -2400..2400) {
        val value = step / 800f
        val seam = PageSlide.seam(value, w)
        check(seam in 0..w)
        val leftX = seam - w
        val rightX = seam
        check(leftX + w == rightX)
        check(kotlin.math.abs(leftX - (PageSlide.first(value) - value) * w) <= 0.501f)
        if (step % 800 == 0) check(seam == w)
    }
    check(PageSlide.seam(-0.5f,800) == 400 && PageSlide.first(-0.5f) == -1)
    check(PageSlide.seam(0.5f,800) == 400 && PageSlide.first(0.5f) == 0)
    println("PASS: 14403 slide positions, wrap, reverse, no overlap")
    val initial = DialPage.defaults()
    check(initial.size == 6 && initial.map { it.code } == (0..5).toList())
    val reordered = DialPage.read(JsonParser.parseString("""[{"kind":"clock"},{"kind":"device","entity":"light.a","title":"书房","slots":["light.a#power",null,"light.a#brightness",null]},{"kind":"media","order":[1,0,3,2]}]"""))!!
    val config = EntityBindings(pages = reordered)
    val roundtrip = DialPage.read(com.google.gson.Gson().toJsonTree(config).asJsonObject["pages"])
    check(roundtrip == reordered)
    val swapped = reordered[1].withSlot(0, "light.a#brightness")
    check(swapped.slots == listOf("light.a#brightness",null,"light.a#power",null))
    check(swapped.withSlot(0,null).slots[2] == "light.a#power")
    check(swapped.entity == "light.a" && swapped.code == 6)
    check(reordered[2].code == 3 && reordered[2].order.indexOf(0) == 1)
    for (bad in listOf("[]","""[{"kind":"clock"}]""","""[{"kind":"media"},{"kind":"media"}]""","""[{"kind":"device","entity":"light.a","order":[0,2,2,3]}]"""))
        check(DialPage.read(JsonParser.parseString(bad)) == null)
    println("PASS: page codec, custom slots, order, clock, invalid layouts")
    val timer = StandbyTimer()
    timer.activity(1000)
    check(!timer.due(60999,60,false) && timer.due(61000,60,false))
    timer.activity(61000, true)
    check(!timer.due(200000,30,false))
    timer.activity(201000)
    check(!timer.due(300000,30,true))
    check(!timer.due(329999,30,false) && timer.due(330000,30,false))
    check(!timer.due(9999999,0,false))
    check(StandbyTimer.decode(null) == 60 && StandbyTimer.decode(JsonParser.parseString("0")) == 0)
    check(StandbyTimer.decode(JsonParser.parseString("10"),180) == 180)
    println("PASS: standby timing, hold, pairing, disabled, legacy defaults")
    val bulb = device("light","on","""{"brightness":128,"supported_color_modes":["brightness"]}""")
    val air = device("climate","cool","""{"hvac_modes":["off","cool","heat"],"temperature":23,"min_temp":16,"max_temp":30,"fan_modes":["low","high"],"swing_modes":["off","on"],"supported_features":1}""")
    val sibling = device("switch","on")
    val statesById = listOf(bulb, air, sibling).associateBy { it.entityId }
    val group = mapOf(air.entityId to listOf(air.entityId, sibling.entityId))
    val functions = DeviceFunctions.all(air.entityId,statesById,group)
    check(functions.take(5).map { it.type } == listOf("power","mode","temperature","fan","swing"))
    check(functions.first().choices.single().data["hvac_mode"] == "off")
    check(functions.any { it.entity == sibling.entityId } && functions.none { it.entity == bulb.entityId })
    check(DeviceFunctions.all(air.entityId,statesById, emptyMap()).all { it.entity == air.entityId })
    check(DeviceFunctions.options(sibling).map { it.type } == listOf("power","status"))
    check(DeviceFunctions.options(bulb.copy(state="unavailable")).all { it.choices.isEmpty() })
    check(!com.google.gson.Gson().toJson(functions).contains("service"))
    val restored = DialPage.read(com.google.gson.Gson().toJsonTree(listOf(swapped)))!!
    check(restored.single() == swapped)
    println("PASS: same-device capabilities, offline guard, slot persistence")
    val dim = DialDrag(bulb)
    dim.move(2f, -5f)
    check(dim.mode == DialDrag.Mode.PRESS && dim.brightness(bulb,true) == null)
    dim.move(4f, -50f)
    check(dim.percent == 75 && dim.brightness(bulb,true) == 75)
    check(dim.brightness(bulb, false) == null)
    check(dim.brightness(bulb.copy(entityId="light.other"),true) == null)
    check(dim.brightness(bulb.copy(state="off"),true) == null)
    check(dim.brightness(device("light","on","""{"brightness":190,"supported_color_modes":["brightness"]}"""),true) == null)
    dim.move(0f, -390f)
    check(dim.percent == 100)
    dim.move(0f, 300f)
    check(dim.percent == 1)
    dim.move(0f, 0f)
    check(dim.brightness(bulb,true) == null)
    dim.move(117f, 75f)
    dim.move(0f, 48f)
    check(dim.mode == DialDrag.Mode.CANCEL && dim.brightness(bulb,true) == null)
    val page = DialDrag(bulb)
    page.move(67f, 14f)
    page.move(5f, 104f)
    check(page.mode == DialDrag.Mode.PAGE && page.brightness(bulb,true) == null)
    for (s in listOf(bulb.copy(state="off"), device("light","on"),device("switch","on"),null)) {
        val ignored = DialDrag(s)
        ignored.move(0f,-76f)
        check(ignored.mode == DialDrag.Mode.CANCEL && ignored.brightness(bulb,true) == null)
    }
    println("PASS: gesture lock, dim preview, cancel, mismatch, bounds, offline, no unintended turn-on")
    for (d in listOf("switch", "input_boolean", "light", "fan", "humidifier")) {
        check(DeviceCatalog.active(device(d, "on")) && !DeviceCatalog.active(device(d, "off")))
        check(DeviceCatalog.quickService(device(d, "unknown")) == null)
        check(DeviceCatalog.quickService(device(d, "unavailable")) == null)
        check(DeviceCatalog.quickService(device(d, "on")) == "turn_off")
        check(DeviceCatalog.quickService(device(d, "off")) == "turn_on")
        check(actions(d, "off").single().service == "turn_on")
        check(actions(d, "on").single().service == "turn_off")
        check(actions(d, "unknown").isEmpty() && actions(d, "unavailable").isEmpty())
    }
    check(actions("light", "on", """{"supported_color_modes":["brightness"]}""").size == 5)
    check(actions("light", "on", """{"supported_color_modes":["onoff"]}""").size == 1)
    check(actions("media_player", "idle", """{"supported_features":1024}""").map { it.service } == listOf("volume_down", "volume_up"))
    check(actions("cover","open","""{"supported_features":15,"device_class":"garage"}""").isEmpty())
    check(actions("cover","closed","""{"supported_features":1,"device_class":"curtain"}""").single().service == "open_cover")
    check(actions("select","a","""{"options":["a","b"]}""").size == 2)
    val heat = actions("climate","heat","""{"hvac_modes":["heat","off"],"preset_modes":["eco"],"supported_features":1,"temperature":24,"target_temp_step":0.5,"min_temp":16,"max_temp":24}""")
    check(heat.size == 4 && heat.last().data["temperature"] == 23.5)
    check(heat.none { it.data["hvac_mode"] == "cool" })
    for (d in listOf("sensor", "binary_sensor", "lock", "alarm_control_panel", "unknown_domain"))
        check(actions(d, "on").isEmpty())
    for (d in listOf("lock","cover","scene","climate","media_player","unknown"))
        check(DeviceCatalog.quickService(device(d, "off")) == null)
    check(!DeviceCatalog.active(device("climate","unavailable")))
    check(DeviceCatalog.active(device("climate","cool")))
    val light = device("light", "on", """{"friendly_name":"Original"}""")
    val fan = device("fan", "off")
    val all = listOf(fan, light).associateBy { it.entityId }
    val aliasData = JsonParser.parseString("""{"light.sample":"  餐灯  ","sensor.lost":"阳台","fan.sample":null,"bad":"无效","sensor.b":1}""")
    val aliases = EntityBindings.readAliases(aliasData)
    check(aliases == mapOf("light.sample" to "餐灯", "sensor.lost" to "阳台"))
    check(EntityBindings.readAliases(null).isEmpty())
    val b = EntityBindings(aliases = aliases)
    check(b.name(light.entityId, light) == "餐灯")
    check(b.name("sensor.lost", null) == "阳台")
    check(b.name(fan.entityId, fan) == fan.friendlyName)
    val ids = listOf("sensor.lost", "fan.sample", "light.sample")
    fun find(kind: String?, text: String) = DeviceCatalog.filter(ids, all, aliases, kind, text)
    check(find(null, "") == ids)
    check(find("light", "original") == listOf(light.entityId))
    check(find(null, "餐灯") == listOf(light.entityId))
    check(find("fan", "灯") == emptyList<String>())
    check(find("sensor", "阳台") == listOf("sensor.lost"))
    check(find(null, "风扇") == listOf(fan.entityId))
    check(find(null, "SAMPLE") == ids.drop(1))
    check(EntityBindings(cover="cover.one").homeIds() == listOf(null, null, "cover.one", null))
    val default = EntityBindings(favorites = ids)
    check(default.homeIds() == ids + listOf(null))
    val manual = default.copy(home = listOf(ids[1], ids[0], null, null))
    check(manual.homeIds() == listOf(ids[1], ids[0], null, null))
    check(manual.favorites == ids && manual.copy(favorites = emptyList()).homeIds() == manual.homeIds())
    check(EntityBindings.readHome(JsonParser.parseString("""[null,"fan.a","fan.a","broken","light.b"]""")) ==
        listOf(null,"fan.a",null,null))
    check(EntityBindings.readHome(null) == null)
    check(EntityBindings(home = emptyList(), favorites = ids).homeIds().all { it == null })
    val byRoom = mapOf("light.sample" to Room("a","卧室"),"fan.sample" to Room("b","客厅"))
    fun grouped(room: String?, kind: String?, q: String) = DeviceCatalog.filter(ids, all, aliases, kind, q, byRoom, room)
    check(grouped(null, null, "卧室") == listOf("light.sample"))
    check(grouped("", null, "") == listOf("sensor.lost"))
    check(grouped("a", "fan", "").isEmpty())
    check(grouped("b", "fan", "sample") == listOf("fan.sample"))
    println("PASS: home slots, alias-independent room filter, unassigned, type intersection")
    println("PASS: alias persistence, search, domain filter, order, missing entities")
    println("PASS: offline, unknown domains, lights, media, covers, selectors, climate limits")
    fun st(id: String, state: String, attrs: String = "{}") = HassState(id, state, JsonParser.parseString(attrs).asJsonObject)
    val env = listOf(
        st("sensor.bedroom_t", "21", """{"device_class":"temperature","unit_of_measurement":"°C","friendly_name":"卧室 温湿度传感器 温度"}"""),
        st("sensor.bedroom_h", "45.5", """{"device_class":"humidity","unit_of_measurement":"%","friendly_name":"卧室 温湿度传感器 湿度"}"""),
        st("sensor.ac_outdoor", "28.9", """{"device_class":"temperature","unit_of_measurement":"°C","friendly_name":"空调 室外环境温度"}"""),
        st("sensor.offline_t", "unavailable", """{"device_class":"temperature","friendly_name":"卫生间 温度"}"""),
        st("weather.home", "partlycloudy", """{"temperature":23.6,"friendly_name":"天气"}""")
    ).associateBy { it.entityId }
    check(StandbyInfo.weather(env, EntityBindings())?.code == "partlycloudy")
    check(StandbyInfo.weather(env, EntityBindings())?.text == "24° 多云")
    check(StandbyInfo.weather(env, EntityBindings(standbyWeather = false)) == null)
    check(StandbyInfo.weather(env, EntityBindings(weatherEntity = "weather.missing"))?.text == "24° 多云")
    val rain = env + ("weather.rain" to st("weather.rain", "pouring", """{"temperature":18.0}"""))
    check(StandbyInfo.weather(rain, EntityBindings(weatherEntity = "weather.rain"))?.text == "18° 雨")
    // 彩云为主、tianqi 备用：彩云不可用时切到 tianqi
    val two = env + ("weather.caiyun" to st("weather.caiyun", "partlycloudy", """{"temperature":26.2}""")) +
        ("weather.tianqi" to st("weather.tianqi", "rainy", """{"temperature":19.4}"""))
    check(StandbyInfo.weather(two, EntityBindings(weatherEntity = "weather.caiyun", weatherBackupEntity = "weather.tianqi"))?.text == "26° 多云")
    val caiyunDown = (two - "weather.home") + ("weather.caiyun" to st("weather.caiyun", "unavailable", """{}"""))
    check(StandbyInfo.weather(caiyunDown, EntityBindings(weatherEntity = "weather.caiyun", weatherBackupEntity = "weather.tianqi"))?.text == "19° 雨")
    check(StandbyInfo.weather(caiyunDown, EntityBindings(weatherEntity = "weather.caiyun"))?.text == "19° 雨")
    check(StandbyInfo.weather(caiyunDown, EntityBindings(weatherEntity = "weather.caiyun", weatherBackupEntity = "weather.missing")) == null)
    val bothDown = caiyunDown + ("weather.tianqi" to st("weather.tianqi", "unknown", """{}"""))
    check(StandbyInfo.weather(bothDown, EntityBindings(weatherEntity = "weather.caiyun", weatherBackupEntity = "weather.tianqi")) == null)
    check(StandbyInfo.indoor(env, EntityBindings()) == "室内 21° · 46%")
    check(StandbyInfo.indoor(env, EntityBindings(standbyIndoor = false)) == null)
    check(StandbyInfo.indoor(env, EntityBindings(tempSensor = "sensor.offline_t", humiditySensor = "sensor.offline_t")) == null)
    val noTemp = env + ("sensor.bedroom_t" to st("sensor.bedroom_t", "unavailable", """{"device_class":"temperature"}"""))
    check(StandbyInfo.indoor(noTemp, EntityBindings()) == "室内 46%")
    val noWeather = env - "weather.home"
    check(StandbyInfo.weather(noWeather, EntityBindings()) == null)
    check(StandbyInfo.indoor(noWeather, EntityBindings()) == "室内 21° · 46%")
    // tianqi 属性：高低温、分钟级降水、空气质量、室外湿度、风
    val tianqi = st(
        "weather.tianqi", "sunny",
        """{"temperature":4.5,"temphigh":7.0,"templow":-2.0,"forecast_minutely":"未来2小时不会下雨","aqi":"90","humidity":49,"wind_bearing":"西北风","wind_speed":3.0,"wind_speed_unit":"km/h"}"""
    )
    val wq = StandbyInfo.weather(mapOf("weather.tianqi" to tianqi), EntityBindings())
    check(wq?.text == "5° 晴")
    check(wq?.highLow == "↑7° ↓-2°")
    check(wq?.details == listOf("未来2小时不会下雨", "空气 良 90", "室外湿度 49%", "西北风 3km/h"))
    // 其他集成只带温度/湿度：不显示高低温与副信息；数值风向角度转中文方位
    check(StandbyInfo.weather(env, EntityBindings())?.highLow == null)
    check(StandbyInfo.weather(env, EntityBindings())?.details?.isEmpty() == true)
    val windOnly = st("weather.wind", "windy", """{"temperature":10,"wind_bearing":270,"wind_speed":12.5,"wind_speed_unit":"km/h"}""")
    check(StandbyInfo.weather(mapOf("weather.wind" to windOnly), EntityBindings())?.details == listOf("西风 12.5km/h"))
    check(StandbyInfo.aqiLevel(50) == "优" && StandbyInfo.aqiLevel(51) == "良" && StandbyInfo.aqiLevel(101) == "轻度" &&
        StandbyInfo.aqiLevel(201) == "重度" && StandbyInfo.aqiLevel(301) == "严重")
    println("PASS: standby weather, indoor sensors, auto-skip outdoor, toggles, missing entities")
    println("PASS: standby high/low, rotating details, AQI levels, wind angle")

    // 拓竹打印机快照（字段取自本机 HA x2d_20p6bj631300043 实体）
    fun pst(id: String, state: String, attrs: String = "{}") = HassState(id, state, JsonParser.parseString(attrs).asJsonObject)
    val pfx = "x2d_20p6bj631300043"
    val printerStates = listOf(
        pst("sensor.${pfx}_print_status", "running"),
        pst("sensor.${pfx}_print_progress", "42"),
        pst("sensor.${pfx}_task_name", "特斯拉EAP_1 + 特斯拉EAP_2", """{"ams_mapping":[{"ams":0,"tray":3}]}"""),
        pst("sensor.${pfx}_current_layer", "45"),
        pst("sensor.${pfx}_total_layer_count", "101"),
        pst("sensor.${pfx}_remaining_time", "1.4"),
        pst("sensor.${pfx}_print_elapsed_time", "0.7"),
        pst("sensor.${pfx}_print_weight", "23.79"),
        pst("sensor.${pfx}_nozzle_temperature", "215"),
        pst("sensor.${pfx}_nozzle_target_temperature", "220"),
        pst("sensor.${pfx}_bed_temperature", "60"),
        pst("sensor.${pfx}_bed_target_temperature", "60"),
        pst("sensor.${pfx}_chamber_temperature", "35"),
        pst("sensor.${pfx}_chamber_target_temperature", "0"),
        pst("sensor.${pfx}_speed_profile", "sport"),
        pst("sensor.${pfx}_ams_1_tray_1", "Empty", """{"color":"#00000000"}"""),
        pst("sensor.${pfx}_ams_1_tray_2", "Bambu PLA Matte", """{"color":"#FFFFFFFF"}"""),
        pst("sensor.${pfx}_ams_1_tray_3", "Bambu PLA Basic", """{"color":"#336699FF"}"""),
        pst("sensor.${pfx}_ams_1_tray_4", "Bambu PLA Basic", """{"color":"#22CC88FF"}"""),
        pst("sensor.${pfx}_ams_1_humidity", "41"),
        pst("sensor.${pfx}_active_tray", "none"),
        pst("sensor.${pfx}_printer_name", "3DP-20P-043"),
        pst("light.${pfx}_chamber_light", "off"),
        pst("binary_sensor.${pfx}_hms_errors", "off"),
        pst("binary_sensor.${pfx}_print_error", "off")
    ).associateBy { it.entityId }
    val pr = PrinterInfo.find(printerStates)!!
    check(pr.prefix == pfx && pr.model == "X2D" && pr.name == "3DP-20P-043")
    check(pr.running && !pr.paused && pr.statusText == "打印中" && pr.progress == 42)
    check(pr.task == "特斯拉EAP_1 + 特斯拉EAP_2" && pr.layer == "45 / 101 层" && pr.speed == "运动")
    check(pr.remaining == "剩余 1 小时 24 分" && pr.elapsed == "42 分钟")
    check(pr.nozzle.text() == "215/220°" && pr.bed.text() == "60/60°" && pr.chamber.text() == "35°")
    check(pr.nozzle.heating && !pr.chamber.heating)
    check(pr.trays.size == 4 && pr.trays[0].empty && !pr.trays[1].empty)
    check(pr.trays[1].color == 0xFFFFFFFF.toInt() && pr.trays[2].color == 0xFF336699.toInt())
    check(pr.activeTray?.slot == 4) // active_tray=none 时按 ams_mapping 的 tray 3 推得料盘 4
    check(pr.amsHumidity == 41 && pr.lightEntity == "light.${pfx}_chamber_light" && !pr.lightOn && pr.errorCount == 0)
    // 暂停：保留进度与剩余时间；完成：固定 100% 并显示重量
    val paused = printerStates + ("sensor.${pfx}_print_status" to pst("sensor.${pfx}_print_status", "pause"))
    val pp2 = PrinterInfo.find(paused)!!
    check(pp2.paused && pp2.progress == 42 && pp2.remaining == "剩余 1 小时 24 分")
    val fin = printerStates + ("sensor.${pfx}_print_status" to pst("sensor.${pfx}_print_status", "finish")) +
        ("sensor.${pfx}_remaining_time" to pst("sensor.${pfx}_remaining_time", "0.0"))
    val fp = PrinterInfo.find(fin)!!
    check(fp.finished && fp.progress == 100 && fp.remaining == null && fp.weight == "23.8 g")
    // 空闲不沿用上一次 100%；离线、失败、错误计数
    val idle = printerStates + ("sensor.${pfx}_print_status" to pst("sensor.${pfx}_print_status", "idle")) +
        ("sensor.${pfx}_print_progress" to pst("sensor.${pfx}_print_progress", "100"))
    val ip = PrinterInfo.find(idle)!!
    check(ip.idle && ip.progress == 0 && ip.task == null)
    val off = printerStates + ("sensor.${pfx}_print_status" to pst("sensor.${pfx}_print_status", "unavailable"))
    check(PrinterInfo.find(off)!!.offline)
    val bad = printerStates + ("sensor.${pfx}_print_status" to pst("sensor.${pfx}_print_status", "failed")) +
        ("binary_sensor.${pfx}_hms_errors" to pst("binary_sensor.${pfx}_hms_errors", "on", """{"Count":2}""")) +
        ("binary_sensor.${pfx}_print_error" to pst("binary_sensor.${pfx}_print_error", "on"))
    val bp = PrinterInfo.find(bad)!!
    check(bp.failed && bp.errorCount == 3)
    check(PrinterInfo.find(emptyMap()) == null)
    check(PrinterInfo.duration(0.02) == "1 分钟" && PrinterInfo.duration(2.0) == "2 小时" && PrinterInfo.duration(2.5) == "2 小时 30 分")
    // 打印机页是可读写的第 8 种页面，且不进默认表盘
    check(DialPage.kinds.last() == "printer")
    check(DialPage.defaults().size == 6 && DialPage.defaults().none { it.kind == "printer" })
    val pg = DialPage.read(JsonParser.parseString("""[{"kind":"printer"},{"kind":"clock"}]"""))
    check(pg != null && pg[0].code == 7 && pg[1].code == 5)
    println("PASS: printer snapshot, progress, layers, temps, AMS trays, finish/pause/idle/offline/failed")
}
