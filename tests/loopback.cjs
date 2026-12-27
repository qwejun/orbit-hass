// Tiny loopback-only HA fixture. The only client is the JVM process spawned below.
const assert = require('node:assert/strict')
const http = require('node:http')
const crypto = require('node:crypto')
const {spawn} = require('node:child_process')
const calls = []
let connections = 0, snapshots = 0, notify, room = '客厅'
const state = (entity_id, value) => ({entity_id,state:value,attributes:{}})
const server = http.createServer((req,res) => {
  assert.equal(req.headers.authorization,'Bearer synthetic')
  res.setHeader('Content-Type','application/json')
  if (req.url === '/api/states') {
    const now = ++snapshots
    const baseline = [state('light.sample','off'),state('media_player.offline','unavailable')]
    if (now <= 2) baseline.push(state('sensor.old','1'))
    if (now === 2) {
      notify('state_changed',{entity_id:'light.sample',new_state:state('light.sample','on')})
      notify('state_changed',{entity_id:'sensor.old',new_state:null})
      setTimeout(() => res.end(JSON.stringify(baseline)),200)
      setTimeout(() => {
        room = '大厅'
        notify('area_registry_updated',{action:'update',area_id:'hall'})
      },600)
    } else res.end(JSON.stringify(baseline))
  } else {
    assert.equal(req.method,'POST')
    calls.push(req.url)
    req.resume()
    res.end('[]')
    if (req.url === '/api/services/light/turn_off') setTimeout(() => active.destroy(),80)
  }
})
let active
server.on('upgrade',(req,socket) => {
  assert.equal(req.url,'/api/websocket')
  const first = ++connections === 1
  active = socket
  const key = crypto.createHash('sha1').update(req.headers['sec-websocket-key']+'258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64')
  socket.write('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: '+key+'\r\n\r\n')
  function send(data) {
    const body = Buffer.from(JSON.stringify(data)), n = body.length
    const frame = Buffer.from(n < 126 ? [129,n] : [129,126,n>>8,n&255])
    socket.write(Buffer.concat([frame,body]))
  }
  const subscribed = {}
  notify = (event_type,data) => {
    assert.ok(subscribed[event_type])
    send({type:'event',id:subscribed[event_type],event:{event_type,data}})
  }
  let lastId = 0
  function receive({type,event_type,id,access_token}) {
    if (type === 'auth') {
      assert.equal(access_token,'synthetic')
      return send({type:'auth_ok'})
    }
    assert.ok(id > lastId)
    lastId = id
    if (type === 'subscribe_events') {
      subscribed[event_type] = id
      return send({id,type:'result',success:true,result:null})
    }
    const lists = {
      'config/area_registry/list':[{area_id:'hall',name:room},{area_id:'study',name:'书房'}],
      'config/device_registry/list':[{id:'box',area_id:'hall'}],
      'config/entity_registry/list':[{entity_id:'light.sample',device_id:'box',area_id:null},
        {entity_id:'fan.override',device_id:'box',area_id:'study'},{entity_id:'sensor.free',device_id:null}]
    }
    assert.ok(lists[type])
    send(first ? {id,type:'result',success:true,result:lists[type]} :
      {id,type:'result',success:false,error:{code:'unauthorized'}})
  }
  let bytes = Buffer.alloc(0)
  socket.on('error',e => {if(e.code !== 'ECONNRESET') throw e})
  socket.on('data',chunk => {
    bytes = Buffer.concat([bytes,chunk])
    while (bytes.length >= 6) {
      const n = bytes[1] & 127
      assert.ok(n < 126 && bytes[0] === 129 && bytes[1] >= 128)
      if (bytes.length < n + 6) break
      const body = bytes.subarray(6,6+n)
      for(let i=0;i<n;i++) body[i] ^= bytes[2+i%4]
      bytes = bytes.subarray(6+n)
      receive(JSON.parse(body.toString()))
    }
  })
  send({type:'auth_required'})
})
server.listen(0,'127.0.0.1',()=>{
  const child = spawn(process.argv[2],['-cp',process.argv[3],'SyncCheckKt',String(server.address().port)],{stdio:'inherit'})
  child.on('exit',code=>{
    active?.destroy()
    server.close()
    assert.equal(code,0)
    assert.equal(connections,2)
    assert.deepEqual(calls,['/api/services/light/turn_off'])
    console.log('PASS: two sessions, exactly one intended service call')
  })
})
