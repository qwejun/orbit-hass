// Run with node tests/webconfig.test.cjs. No network or real HA credentials.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const vm = require('node:vm')
const html = fs.readFileSync(__dirname + '/../app/src/main/assets/webconfig.html', 'utf8')
const script = html.split('<script>')[1].split('</script>')[0]
new vm.Script(script)
const nodes = {}
function element() {
  return {
    value: '', children: [], setAttribute(k, v) { this[k] = v },
    querySelector() { return null }, focus() {}, remove() {},
    appendChild(node) { this.children.push(node) },
    addEventListener(event, fn) { this[event] = fn },
    set textContent(value) { this.children = []; this.text = value }
  }
}
for (const [,id] of html.matchAll(/ id="([^"]+)"/g)) nodes[id] = element()
const ids = Array.from({length: 6}, (_, i) => 'climate.test' + i)
const saved = {aliases: {'sensor.missing':'窗边', 'light.a':'主灯'}, climates: ids.slice(0, 4), blankets: ids.slice(4), favorites: ['sensor.missing'], lights: [null, 'light.a', null, null]}
const states = [...ids, 'light.a', ...Array.from({length: 720}, (_, i) => 'switch.device' + i)]
  .map(entityId => ({entityId, name: entityId, domain: entityId.split('.')[0]}))
const ctx = {
  document: {getElementById: id => nodes[id], createElement: element, createTextNode: text => ({nodeValue: text}), querySelectorAll: () => []},
  state: {probe: {states}}
}
vm.runInNewContext(script.slice(script.indexOf('function el('), script.indexOf('function post(')), ctx)
ctx.applyBindings(saved)
nodes.room.value = '新房间'
const extract = () => JSON.parse(JSON.stringify(ctx.collectBindings()))
for (const key of Object.keys(saved)) assert.deepEqual(extract()[key], saved[key])
assert.equal(extract().roomName, '新房间')
nodes.findDevice.value = 'device719'
nodes.findDevice.input()
assert.equal(nodes.matches.children.length, 1)
nodes.matches.children[0].children[1].click()
assert.deepEqual(extract().favorites, ['sensor.missing','switch.device719'])
nodes.pinned.children[1].children[1].click()
assert.deepEqual(extract().favorites, ['switch.device719','sensor.missing'])
nodes.pinned.children[1].children[2].click()
assert.deepEqual(extract().favorites, ['switch.device719'])
nodes.deviceType.value = 'light'
nodes.deviceType.change()
assert.equal(nodes.matches.children.length, 0)
nodes.findDevice.value = '主灯'
nodes.findDevice.input()
assert.equal(nodes.matches.children.length, 1)
const row = nodes.matches.children[0]
row.children[0].click()
const rename = row.children[2]
rename.value = '  餐桌  '
rename.input()
assert.equal(extract().aliases['light.a'], '餐桌')
assert.equal(extract().lights[1], 'light.a')
assert.equal(extract().aliases['sensor.missing'], '窗边')
rename.value = ''
rename.input()
assert.equal(extract().aliases['light.a'], undefined)
nodes.deviceType.value = 'switch'
nodes.findDevice.value = ''
nodes.deviceType.change()
assert.equal(nodes.matches.children.length, 40)
nodes.moreDevices.click()
assert.equal(nodes.matches.children.length, 80)
ctx.applyBindings({climate:ids[0]})
assert.deepEqual(extract().aliases, {})
assert.equal(extract().climates[0], ids[0])
assert.deepEqual(extract().blankets, [null,null])
ctx.applyBindings({cover:'cover.one'})
assert.deepEqual(Array.from(ctx.homeLayout()),[null,null,'cover.one',null])
assert.equal(extract().standbySeconds,60)
for (const sec of [0,30,60,180,300]) {
  ctx.applyBindings({standbySeconds:sec})
  assert.equal(extract().standbySeconds,sec)
}
ctx.applyBindings({standbySeconds:1})
assert.equal(extract().standbySeconds,60)
states[0].areaId = 'kitchen'
states[0].areaName = '厨房'
states[1].areaId = 'hall'
states[1].areaName = '客厅'
ctx.applyBindings({favorites:ids})
assert.equal(nodes.deviceArea.hidden,false)
assert.equal(extract().home,null)
nodes.home2.onclick()
nodes.deviceArea.value = 'hall'
nodes.deviceArea.change()
assert.equal(nodes.matches.children.length,1)
nodes.matches.children[0].children[1].click()
assert.deepEqual(extract().home,[ids[0],ids[2],ids[1],ids[3]])
nodes.home1.onclick()
nodes.clearHome.onclick()
const persisted = extract()
ctx.applyBindings(persisted)
assert.deepEqual(extract().home,[ids[0],null,ids[1],ids[3]])
assert.deepEqual(extract().favorites,ids)
nodes.home0.onclick()
nodes.deviceArea.value = '-unassigned-'
nodes.deviceArea.change()
nodes.deviceType.value = 'climate'
nodes.deviceType.change()
assert.equal(nodes.matches.children.length,4)
nodes.autoHome.onclick()
assert.equal(extract().home,null)
ctx.applyBindings({home:[null,null,null,null]})
assert.deepEqual(extract().home,[null,null,null,null])
nodes.findDevice.value = '厨房'
nodes.findDevice.input()
assert.equal(nodes.matches.children.length,1)
console.log('PASS: rooms, unassigned, home swap, manual blanks, restored favorites, form round-trip')
console.log('PASS: 727 entities, legacy config, empty slots, six thermostats, missing favorite, search, add, reorder, remove, type, short name, paging')

const ac = states[0], aux = states[1], other = states[2]
ac.group = aux.group = ac.entityId
ac.functions = ['power','mode','temperature','fan','swing','status'].map(k=>({key: ac.entityId+'#'+k,label:k}))
aux.functions = [{key:aux.entityId+'#power',label:'辅助'}]
other.functions = [{key:other.entityId+'#power',label:'其他'}]
ctx.applyBindings({})
assert.equal(extract().pages.length,8)
assert.equal(ctx.addPage('device',ac.entityId),true)
assert.equal(ctx.addPage('device',aux.entityId),false)
assert.equal(ctx.addPage('device','missing.id'),false)
ctx.movePage(8,0)
ctx.swapTiles(0,1)
assert.equal(ctx.setFunction(1,other.functions[0].key),false)
assert.equal(ctx.setFunction(1,aux.functions[0].key),true)
assert.equal(ctx.setFunction(0,ac.functions[4].key),true)
ctx.setFunction(3,ac.functions[4].key)
const first=extract().pages[0]
assert.deepEqual(first.order,[1,0,2,3])
assert.deepEqual(first.slots,[aux.functions[0].key,ac.functions[3].key,ac.functions[2].key,ac.functions[4].key])
ctx.applyBindings(extract())
assert.deepEqual(extract().pages[0],first)
ctx.removePage()
assert.equal(extract().pages.length,8)
ctx.undoPage()
assert.deepEqual(extract().pages[0],first)
ctx.applyBindings({pages:[first,ctx.makePage('clock')]})
ctx.removePage()
assert.equal(extract().pages.length,2)
console.log('PASS: device grouping, same-device replacement, swap, reorder, undo, clock-only guard, reload')

// standby weather + indoor temperature/humidity
ctx.applyBindings(saved)
assert.equal(extract().standbyWeather,true)
assert.equal(extract().standbyIndoor,true)
assert.equal(extract().weatherEntity,null)
ctx.applyBindings({standbyWeather:false,standbyIndoor:false,weatherEntity:'weather.home'})
assert.equal(extract().standbyWeather,false)
assert.equal(extract().standbyIndoor,false)
assert.equal(extract().weatherEntity,'weather.home')
ctx.applyBindings({})
assert.equal(extract().standbyWeather,true)
assert.equal(extract().weatherEntity,null)
states.push({entityId:'weather.home',name:'天气',domain:'weather',state:'partlycloudy',temperature:23.6})
states.push({entityId:'sensor.bed_t',name:'卧室 温度',domain:'sensor',state:'21',deviceClass:'temperature'})
states.push({entityId:'sensor.bed_h',name:'卧室 湿度',domain:'sensor',state:'45.5',deviceClass:'humidity'})
states.push({entityId:'sensor.ac_outdoor',name:'空调 室外环境温度',domain:'sensor',state:'28.9',deviceClass:'temperature'})
ctx.applyBindings({})
assert.equal(ctx.standbyWeatherText(extract()),'24° 多云')
assert.equal(ctx.standbyIndoorText(extract()),'室内 21° · 46%')
ctx.applyBindings({standbyWeather:false})
assert.equal(ctx.standbyWeatherText(extract()),'')
ctx.applyBindings({weatherEntity:'weather.other'})
assert.equal(ctx.standbyWeatherText(extract()),'24° 多云') // 主实体缺失时自动回退到其他可用天气
ctx.applyBindings({weatherEntity:'weather.home',standbyWeather:true})
assert.equal(ctx.standbyWeatherText(extract()),'24° 多云')
states.splice(states.findIndex(s => s.entityId === 'weather.home'), 1) // 仅保留彩云与 tianqi 两个天气，验证主备切换
ctx.applyBindings({weatherEntity:'weather.caiyun',weatherBackupEntity:'weather.tianqi'})
assert.equal(extract().weatherBackupEntity,'weather.tianqi')
assert.equal(ctx.standbyWeatherText(extract()),'') // 主实体不可用且指定备用也不可用时隐藏
states.push({entityId:'weather.caiyun',name:'彩云天气',domain:'weather',state:'partlycloudy',temperature:26.2})
states.push({entityId:'weather.tianqi',name:'杭州',domain:'weather',state:'rainy',temperature:19.4})
ctx.applyBindings({weatherEntity:'weather.caiyun',weatherBackupEntity:'weather.tianqi'})
assert.equal(ctx.standbyWeatherText(extract()),'26° 多云')
states.find(s=>s.entityId==='weather.caiyun').state='unavailable'
assert.equal(ctx.standbyWeatherText(extract()),'19° 雨') // 彩云不可用回退 tianqi
ctx.applyBindings({weatherEntity:'weather.caiyun',weatherBackupEntity:'weather.missing'})
assert.equal(ctx.standbyWeatherText(extract()),'') // 显式备用不可用不再自动跳别家
ctx.applyBindings({weatherEntity:'weather.caiyun',weatherBackupEntity:''})
assert.equal(ctx.standbyWeatherText(extract()),'19° 雨') // 备用留空自动回退
assert.equal(extract().weatherBackupEntity,null)
states.find(s=>s.entityId==='weather.tianqi').state='unavailable'
assert.equal(ctx.standbyWeatherText(extract()),'') // 两者都不可用隐藏
states.find(s=>s.entityId==='weather.caiyun').state='partlycloudy'
states.find(s=>s.entityId==='weather.tianqi').state='rainy'
ctx.applyBindings({weatherEntity:'weather.caiyun',weatherBackupEntity:null,standbyWeather:true})
ctx.applyBindings({standbyIndoor:false})
assert.equal(ctx.standbyIndoorText(extract()),'')
console.log('PASS: standby weather and indoor toggles, entity choice, preview text, outdoor skip')

// printer page (Bambu Lab) preview summary
states.push({entityId:'sensor.x2d_1_print_status',name:'X2D 打印状态',domain:'sensor',state:'running'})
states.push({entityId:'sensor.x2d_1_print_progress',name:'X2D 打印进度',domain:'sensor',state:'42'})
states.push({entityId:'sensor.x2d_1_nozzle_temperature',name:'X2D 喷嘴温度',domain:'sensor',state:'215'})
states.push({entityId:'sensor.x2d_1_bed_temperature',name:'X2D 热床温度',domain:'sensor',state:'60.4'})
ctx.applyBindings({pages:[{kind:'printer',entity:'',title:'',order:[0,1,2,3],slots:[null,null,null,null]}]})
var pv = ctx.printerSummary()
assert.equal(pv.text, '打印中')
assert.equal(pv.progress, 42)
assert.equal(Math.round(pv.nozzle), 215)
assert.equal(Math.round(pv.bed), 60)
assert.equal(ctx.previewTiles(extract().pages[0], extract(), [])[0].status, '42%')
states.find(s=>s.entityId==='sensor.x2d_1_print_status').state = 'finish'
ctx.applyBindings({})
assert.equal(ctx.printerSummary().progress, 100)
assert.equal(ctx.printerSummary().text, '已完成')
assert.equal(ctx.addPage('printer'), false) // 默认表盘已含打印机页
console.log('PASS: printer summary, progress, finish, template present')

// vacuum page (Roborock) preview summary
states.push({entityId:'vacuum.ke_ting_p10_pro',name:'P10 Pro',domain:'vacuum',state:'docked'})
states.push({entityId:'sensor.ke_ting_p10_pro_status',name:'P10 Pro 状态',domain:'sensor',state:'charging'})
states.push({entityId:'sensor.ke_ting_p10_pro_battery',name:'P10 Pro 电池',domain:'sensor',state:'73'})
states.push({entityId:'sensor.ke_ting_p10_pro_cleaning_progress',name:'P10 Pro 清扫进度',domain:'sensor',state:'0'})
states.push({entityId:'sensor.ke_ting_p10_pro_current_room',name:'P10 Pro 当前房间',domain:'sensor',state:'客厅'})
ctx.applyBindings({pages:[{kind:'vacuum',entity:'',title:'',order:[0,1,2,3],slots:[null,null,null,null]}]})
var vv = ctx.vacuumSummary()
assert.equal(vv.text, '充电中')
assert.equal(vv.battery, 73)
assert.equal(vv.progress, 0)
assert.equal(vv.room, '客厅')
assert.equal(vv.active, false)
assert.equal(ctx.previewTiles(extract().pages[0], extract(), [])[1].status, '73%')
states.find(s=>s.entityId==='vacuum.ke_ting_p10_pro').state = 'cleaning'
states.find(s=>s.entityId==='sensor.ke_ting_p10_pro_status').state = 'cleaning'
states.find(s=>s.entityId==='sensor.ke_ting_p10_pro_cleaning_progress').state = '42'
ctx.applyBindings({pages:[{kind:'vacuum',entity:'',title:'',order:[0,1,2,3],slots:[null,null,null,null]}]})
assert.equal(ctx.vacuumSummary().text, '清扫中')
assert.equal(ctx.vacuumSummary().progress, 42)
assert.equal(ctx.vacuumSummary().active, true)
assert.equal(ctx.previewTiles(extract().pages[0], extract(), [])[2].status, '42%')
assert.equal(ctx.addPage('vacuum'), false) // 默认表盘已含扫地机页
console.log('PASS: vacuum summary, battery, cleaning progress, template present')
