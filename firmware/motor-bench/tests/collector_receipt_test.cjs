'use strict';
const assert=require('node:assert/strict'),fs=require('node:fs'),path=require('node:path'),os=require('node:os');
const {performance}=require('node:perf_hooks');
const {collect}=require('../../../scripts/collect-wheel-speed.cjs');
const dir=fs.mkdtempSync(path.join(os.tmpdir(),'mibot-receipt-')),secrets=path.join(dir,'secrets.h');
fs.writeFileSync(secrets,'#define MIBOT_ADMIN_TOKEN "abcdefghijklmnopqrstuvwxyzABCDEF"');
async function trial(fault){
 let owner='NONE',armed=false,pwm=0,stops=0;const sent=[];
 global.fetch=async()=>({ok:true,text:async()=> 'synthetic-ticket'});
 global.WebSocket=class {
  constructor(){this.readyState=1;this.bufferedAmount=0;queueMicrotask(()=>this.onopen());}
  send(text){
   sent.push(text);const t=text.split(' '),session=t[0]==='SESSION',op=session?'SESSION':t[4];
   if(op==='HELLO')owner='WIFI';if(op==='ARM')armed=true;
   if(op==='DRIVE')pwm=80;if(op==='STOP'){armed=false;pwm=0;stops++;}
   const ack={session:5,epoch:session?1:Number(t[2]),seq:session?0:Number(t[3]),result:op,ok:true};
   if((fault==='motion-ack'&&op==='DRIVE')||(fault==='stop-ack'&&op==='STOP'&&stops>1)||(fault==='arm-ack'&&op==='ARM'))return;
   const s={boot:1,firmware:'SYNTHETIC',at:Math.floor(performance.now()),ack,
    owner,ownerSession:owner==='WIFI'?5:0,armed,fault:false,encoderValid:15,speedHealthy:15,speedFault:Array(4).fill('NONE'),
    pwm:Array(4).fill(pwm),targetPwm:Array(4).fill(pwm),counts:Array(4).fill(1),measuredCps:Array(4).fill(0),targetCps:Array(4).fill(0)};
   queueMicrotask(()=>this.onmessage({data:JSON.stringify(s)}));
  }
  close(){this.readyState=3;this.onclose();}
 };
 const output=path.join(dir,fault+'.jsonl');
 await assert.rejects(collect({ip:'192.168.1.1',wheel:'ALL',target:80,mode:'PWM',duration:200,secrets,output,execute:true,expectedFirmware:'SYNTHETIC',expectedBoot:1,fieldConfirmed:true}),
  fault==='motion-ack'?/No correlated motion ACK/:fault==='stop-ack'?/STOP ACK\/zero not confirmed/:/ACK timeout/);
 const meta=JSON.parse(fs.readFileSync(output+'.meta.json','utf8'));
 assert.equal(meta.status,'FAILED');assert.equal(pwm,0);assert.equal(armed,false);
 if(fault==='arm-ack'){
  assert.ok(stops>=2,'Unacknowledged ARM still requires another STOP');
  assert.equal(sent.filter(c=>c.includes(' DRIVE ')).length,0);
 }
 const events=fs.readFileSync(output+'.events.jsonl','utf8').trim().split('\n').map(JSON.parse);
 assert.ok(events.some(e=>e.command==='STOP'));assert.ok(events.every(e=>Number.isFinite(e.hostMs)));
}
const originalFetch=global.fetch,originalWebSocket=global.WebSocket;
(async()=>{try{for(const fault of ['motion-ack','stop-ack','arm-ack'])await trial(fault);console.log('PASS: missing motion ACK, missing STOP ACK and lost ARM ACK fail closed; TX evidence retained');}
 finally{global.fetch=originalFetch;global.WebSocket=originalWebSocket;}})().catch(e=>{console.error(e);process.exitCode=1});
