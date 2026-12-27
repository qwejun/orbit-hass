// Isolated HA Assist mock. No microphone, accounts, real appliances, external requests or npm packages.
const assert = require('node:assert/strict')
const {spawn} = require('node:child_process')
const http = require('node:http')
const crypto = require('node:crypto')
const server = http.createServer(() => { throw Error('Unexpected REST or service call') })
let count = 0, verified = 0, turns = 0
const sockets = new Set()
server.on('upgrade', (req, socket) => {
  const n = ++count
  sockets.add(socket)
  socket.on('close', () => sockets.delete(socket))
  socket.on('error', err => { if (!['ECONNRESET','EPIPE'].includes(err.code)) throw err })
  assert.equal(req.url,'/api/websocket')
  const key=crypto.createHash('sha1').update(req.headers['sec-websocket-key']+'258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64')
  socket.write('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: '+key+'\r\n\r\n')
  let id = 0, run = 0, frames = 0, done = false
  function send(data) {
    const body = Buffer.from(JSON.stringify(data)), length = body.length
    const header = Buffer.from(length < 126 ? [129,length] : [129,126,length>>8,length&255])
    socket.write(Buffer.concat([header,body]))
  }
  function event(type,data={}) {send({type:'event',id,event:{type,data}})}
  function json(msg) {
    if (msg.type === 'auth') {
      assert.equal(msg.access_token,'synthetic')
      return send({type:'auth_ok'})
    }
    assert.ok(msg.id > id)
    id = msg.id
    if (msg.type === 'assist_pipeline/pipeline/list') {
      const config = {id:'preferred',wake_word_entity:n===3?null:'wake_word.demo',wake_word_id:'ok_nabu',stt_engine:'test',tts_engine:'test'}
      return send({type:'result',id,success:true,result:{preferred_pipeline:'preferred',pipelines:[{id:'other'},config]}})
    }
    assert.equal(msg.type,'assist_pipeline/run')
    assert.notEqual(n,3)
    assert.equal(msg.start_stage,'wake_word')
    assert.equal(msg.pipeline,'preferred')
    assert.equal(msg.end_stage,n===2?'intent':'tts')
    assert.deepEqual(msg.input,{sample_rate:16000,timeout:3})
    assert.equal(msg.conversation_id,n===1 && run===2?'thread-test':undefined)
    frames=0; run++; turns++; done=false
    if (n===4) return socket.destroy()
    send({type:'result',id,success:true,result:null})
    send({type:'event',id:id-1,event:{type:'wake_word-end',data:{wake_word_output:{wake_word_id:'stale'}}}})
    event('run-start',{runner_data:{stt_binary_handler_id:n===5?456:197}})
    if(n!==5) event('wake_word-start')
  }
  function binary(body) {
    assert.ok(!done && n<3 && run>0 && frames<11)
    assert.equal(body.length,1601)
    assert.equal(body[0],197)
    frames++; verified++
    if(frames<=8)assert.equal(body[2],0)
    else assert.equal(body[2],18)
    if(frames===10) {
      if(n===1 && run===1) {
        done=true
        event('error',{code:'wake-word-timeout'})
        event('run-end')
        return
      }
      event('wake_word-end',{wake_word_output:{wake_word_id:'ok_nabu'}})
      event('stt-start')
    } else if(frames===11) {
      done=true
      event('stt-vad-end')
      event('stt-end',{stt_output:{text:'打开模拟灯'}})
      event('intent-start')
      event('intent-end',{intent_output:{conversation_id:'thread-test',response:{speech:{plain:{speech:'已打开模拟灯'}}}}})
      if(n===1) event('tts-end',{tts_output:{url:'/api/tts_proxy/sample.mp3'}})
      event('run-end')
    }
  }
  let bytes=Buffer.alloc(0)
  socket.on('data',chunk=>{
    bytes=Buffer.concat([bytes,chunk])
    while(bytes.length>=6) {
      const length=bytes[1]&127, extended=length===126, offset=extended?8:6
      assert.ok(length<127 && bytes[1]>=128)
      const size=extended?bytes.readUInt16BE(2):length
      if(bytes.length<offset+size)break
      const opcode=bytes[0],body=bytes.subarray(offset,offset+size)
      for(let i=0;i<size;i++)body[i]^=bytes[offset-4+i%4]
      bytes=bytes.subarray(offset+size)
      if(opcode===129)json(JSON.parse(body.toString()))
      else { assert.equal(opcode,130);binary(body) }
    }
  })
  send({type:'auth_required'})
})
server.listen(0,'127.0.0.1',()=>{
  const child=spawn(process.argv[2],['-cp',process.argv[3],'VoiceCheckKt',String(server.address().port)],{stdio:'inherit'})
  child.on('exit',code=>{
    for (const socket of sockets)socket.destroy()
    server.close()
    assert.equal(code,0)
    assert.equal(count,5)
    assert.equal(turns,6)
    assert.equal(verified,43)
    console.log('PASS: five real WS connections, six wake-gated runs, 43 PCM frames, zero REST/device calls')
  })
})
