'use strict';
const assert=require('node:assert/strict'),fs=require('node:fs'),path=require('node:path'),os=require('node:os');
const {collect}=require('../../../scripts/collect-wheel-speed.cjs');
const dir=fs.mkdtempSync(path.join(os.tmpdir(),'mibot-collector-')),secrets=path.join(dir,'fixture.h');
fs.writeFileSync(secrets,'#define MIBOT_ADMIN_TOKEN "abcdefghijklmnopqrstuvwxyzABCDEF"'); // Fake test token.
async function check(stage){
 let socket;
 global.fetch=async()=>({ok:true,text:async()=> 'fixture-ticket'});
 global.WebSocket=class {
  constructor(){socket=this;this.readyState=1;this.sent=[];queueMicrotask(()=>this.onopen());}
  send(command){this.sent.push(command);if(stage==='ack'&&command.startsWith('SESSION '))queueMicrotask(()=>this.onmessage({data:JSON.stringify({boot:1,firmware:'SYNTHETIC',owner:'NONE',at:1,ack:{result:'SESSION',ok:true,session:5}})}));}
  close(){this.readyState=3;this.onclose();}
 };
 const output=path.join(dir,stage+'.jsonl'),start=Date.now();
 await assert.rejects(collect({ip:'192.168.1.1',wheel:'ALL',target:80,right:-80,mode:'PWM',duration:1000,secrets,output,execute:true,expectedFirmware:'SYNTHETIC',expectedBoot:1,fieldConfirmed:true}),stage==='handshake'?/Connection timeout/:/ACK timeout/);
 assert.ok(Date.now()-start<4500,'Request failure must be bounded');
 const meta=JSON.parse(fs.readFileSync(output+'.meta.json','utf8'));
 assert.equal(meta.status,'FAILED');assert.match(meta.failure,/timeout/);
 assert.equal(socket.sent.filter(s=>/ (ARM|DRIVE|WHEEL|SPEED|SPEEDWHEEL)( |$)/.test(s)).length,0,'No motion after a failed request');
 assert.equal(socket.readyState,3,'Failed transport must close');
}
const originalFetch=global.fetch,originalWebSocket=global.WebSocket;
(async()=>{try{await check('handshake');await check('ack');console.log('PASS: bounded handshake/ACK timeout, FAILED evidence, closed transport, zero ARM/motion sends');}finally{global.fetch=originalFetch;global.WebSocket=originalWebSocket;}})().catch(e=>{console.error(e);process.exitCode=1});
