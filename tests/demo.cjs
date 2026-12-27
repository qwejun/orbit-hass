// Generate an offline editor from the APK asset. Synthetic data only.
const fs = require('node:fs')
const path = require('node:path')
let html = fs.readFileSync(path.join(__dirname,'../app/src/main/assets/webconfig.html'), 'utf8')
const start = html.indexOf('<h2>连接设备</h2>')
const end = html.indexOf('</section>', start)
if (start < 0 || end < 0) throw Error('Cannot locate connection card')
html = html.slice(0,start) + `
<h2>离线体验</h2>
<p>点电源试开关，长按任一功能圆钮更换功能。拖动表盘排序，滑动中央圆盘翻页。数据只保存在这个浏览器里。</p>
<label for="room">常用总览标题</label><input id="room" value="客厅">
<div class="actions"><button id="btnSave" class="btn" type="button">恢复示例</button>
<button id="sleepNow" class="btn" type="button">预览待机</button></div>
` + html.slice(end)
html = html.replace('Orbit 配置','Orbit · 圆屏体验').replace('局域网','离线演示 / 1.6.0')
  .replace('完成后点「保存」，不会改动 HA 中的名称。','仅使用模拟设备。')
  .replaceAll('保存到圆屏','保存在此浏览器')
  .replace('<head>', '<head><meta http-equiv="Content-Security-Policy" content="default-src \'none\'; style-src \'unsafe-inline\'; script-src \'unsafe-inline\'">')
html = html.slice(0, html.indexOf('  function post(')) + `
  var entities=[], storageKey='orbit-demo-v28', waiting=false, lastInput=Date.now(), asleep=false;
  function add(id,name,state,funcs,area) {
    var d={entityId:id,name:name,domain:id.split('.')[0],state:state,areaId:area||'客厅',areaName:area||'客厅'};
    d.functions=funcs.concat([['status','状态',labelState(d)]]).map(function(a){
      return {key:id+'#'+a[0],label:a[1],status:a[2],active:a[3]===true};
    });
    entities.push(d);
    return d;
  }
  var air=add('climate.ac','客厅空调','cool',[
    ['power','电源','已开',true],['mode','模式','制冷',true],['temperature','温度','24°'],['fan','风速','自动'],
    ['swing','摆风','上下'],['preset','预设','舒适']]);
  air.modes=['off','cool','heat','dry','fan_only']; air.target=24;
  add('light.main','主灯','on',[['power','电源','已开',true],['brightness','亮度','75%',true],['level25','25%','亮度'],['level75','75%','亮度',true],['level50','50%','亮度'],['level100','100%','亮度']]);
  add('fan.floor','循环扇','off',[['power','电源','已关'],['speed','风速','25%'],['oscillate','摇头','已关'],['preset','预设','自然风']]);
  add('cover.window','窗帘','closed',[['open_cover','打开',''],['stop_cover','停止',''],['close_cover','关闭','']]);
  add('media_player.main','音箱','playing',[['media_previous_track','上一首',''],['media_pause','暂停',''],['volume_up','音量 ＋',''],['media_next_track','下一首',''],['media_play','播放','']]);
  add('switch.plug','台灯插座','off',[['power','电源','已关']],'书房');
  add('light.desk','阅读灯','off',[['power','电源','已关']],'书房');
  add('sensor.temp','温度','24°C',[]);add('sensor.humi','湿度','56%',[]);
  add('sensor.pm','PM2.5','12',[]);add('sensor.co2','CO₂','540',[]);add('sensor.lux','光照','320',[]);
  state.probe={states:entities};
  setProbeUi(true);
  var defaults={roomName:'客厅',favorites:['light.main','climate.ac','cover.window','media_player.main'],lights:['light.main','light.desk'],
    climates:['climate.ac'],mediaPlayer:'media_player.main',cover:'cover.window',tempSensor:'sensor.temp',humiditySensor:'sensor.humi',
    co2Sensor:'sensor.co2',pm25Sensor:'sensor.pm',luxSensor:'sensor.lux'};
  function loadDemo(b){
    el('room').value=b.roomName;
    applyBindings(b);
    if(!b.pages){
      pages=['climate.ac','light.main','fan.floor','cover.window'].map(function(id){return makePage('device',id);}).concat(pages);
      goPage(0);
    }
  }
  function tryDevice(p,i){
    var key=p.slots[p.order[i]], f=functionsFor(p).find(function(o){return o.key===key;});
    if(!f){showFunctions(i);return;}
    var type=key.split('#')[1],d=devices[p.entity];
    if(type==='power'){
      f.active=!f.active;
      d.state=f.active?(d===air?'cool':'on'):'off';
      f.status=f.active?'已开':'已关';
      d.functions.forEach(function(o){
        if(o.key.endsWith('#status'))o.status=labelState(d);
        if(o.key.endsWith('#mode')){o.status=labelState(d);o.active=f.active;}
        if(o.key.endsWith('#brightness')){o.status=f.active?'75%':'已关';o.active=f.active;}
        if(o.key.includes('#level'))o.active=f.active && o.key.endsWith('75');
      });
    } else if(type.startsWith('level')||type==='brightness') {
      var pct=type==='brightness'?'50%':type.slice(5)+'%';
      d.state='on';
      d.functions.forEach(function(o){
        if(o.key.endsWith('#brightness')){o.status=pct;o.active=true;}
        if(o.key.endsWith('#power')){o.status='已开';o.active=true;}
        if(o.key.includes('#level'))o.active=o.label===pct;
      });
    } else {
      var values={mode:['制冷','制热','除湿'],temperature:['24°','25°','26°'],fan:['自动','低','高'],swing:['上下','左右','已关'],preset:['舒适','睡眠'],speed:['25%','50%','75%'],oscillate:['已开','已关']}[type];
      if(values)f.status=values[(values.indexOf(f.status)+1)%values.length];
      if(type==='mode')d.state=['cool','heat','dry'][values.indexOf(f.status)];
      if(type==='oscillate')f.active=f.status==='已开';
      if(type==='open_cover')d.state='open';
      if(type==='close_cover')d.state='closed';
    }
    paintFace();
    el('dialNote').textContent='模拟 · '+f.label+' '+f.status+'　长按可更换功能';
  }
  function sleep(){
    if(asleep)return;
    asleep=true;
    el('fnPanel').hidden=true;
    el('face').classList.add('clock');el('clockFace').hidden=false;tickClock();
  }
  el('clockFace').onclick=function(){asleep=false;goPage(pages.findIndex(function(p){return p.kind!=='clock';}));};
  el('sleepNow').onclick=function(){sleep();el('face').scrollIntoView({block:'center'});};
  ['pointerdown','pointerup','pointercancel','keydown','input'].forEach(function(type){
    window.addEventListener(type,function(){lastInput=Date.now();waiting=type==='pointerdown';asleep=false;});
  });
  setInterval(function(){var delay=Number(el('standby').value);
    if(!waiting && delay && Date.now()-lastInput>=delay*1000 && !document.activeElement.matches('input,select'))sleep();
  },500);
  el('btnSave').onclick=function(){try{localStorage.removeItem(storageKey);}catch(e){} location.reload();};
  el('finish').onclick=function(){
    try {localStorage.setItem(storageKey,JSON.stringify(collectBindings()));el('dialNote').textContent='已保存在此浏览器，刷新可验证。';}
    catch(e){el('dialNote').textContent='浏览器未启用本地存储，布局仅本次有效。';}
    el('face').scrollIntoView({block:'center'});
  };
  var saved;
  try{saved=JSON.parse(localStorage.getItem(storageKey));}catch(e){}
  loadDemo(saved||defaults);
})();
</script></body></html>`
if (html.includes('fetch(') || html.includes('type="password"')) throw Error('Unexpected live form')
new Function(html.split('<script>')[1].split('</script>')[0])
fs.writeFileSync(process.argv[2] || 'Orbit-demo.html',html)
