const assert=require('node:assert/strict'),fs=require('node:fs'),path=require('node:path'),os=require('node:os');
const {performance}=require('node:perf_hooks');const {collect}=require('../../../scripts/collect-wheel-speed.cjs');const {observe}=require('../../../scripts/observe-wheel-window.cjs');
const dir=fs.mkdtempSync(path.join(os.tmpdir(),'mibot-short-')),secrets=path.join(dir,'secrets.h');
fs.writeFileSync(secrets,'#define MIBOT_ADMIN_TOKEN "abcdefghijklmnopqrstuvwxyzABCDEF"');
let armed=false,pwm=0,epoch=1,socket,owner='NONE',counts=1;const sent=[];
global.fetch=async()=>({ok:true,text:async()=> 'synthetic-ticket'});
global.WebSocket=class {
 constructor(){socket=this;this.readyState=1;this.bufferedAmount=0;queueMicrotask(()=>this.onopen());}
 send(text){sent.push({text,at:performance.now()});let ack;
  if(text.startsWith('SESSION '))ack={session:5,seq:0,result:'SESSION',ok:true};
  else {const t=text.split(' ');epoch=Number(t[2]);const op=t[4];if(op==='HELLO')owner='WIFI';if(op==='ARM')armed=true;if(op==='STOP'){armed=false;pwm=0;}if(op==='DRIVE'){pwm=Number(t[5]);counts+=4;}ack={session:5,seq:Number(t[3]),result:op,ok:true};}
  ack.epoch=epoch;
  queueMicrotask(()=>this.onmessage({data:JSON.stringify({boot:1,firmware:'SYNTHETIC',at:Math.floor(performance.now()),epoch,ack,
   armed,pwm:Array(4).fill(pwm),targetPwm:Array(4).fill(pwm),counts:Array(4).fill(counts),measuredCps:[0,0,0,0],targetCps:[0,0,0,0],
   fault:false,encoderValid:15,speedHealthy:15,speedFault:Array(4).fill('NONE'),owner,ownerSession:owner==='WIFI'?5:0})}));
 }
 close(){this.readyState=3;this.onclose();}
};
(async()=>{
 const output=path.join(dir,'short.jsonl');
 await collect({ip:'192.168.1.2',wheel:'ALL',target:100,right:100,mode:'PWM',duration:200,secrets,output,execute:true,expectedFirmware:'SYNTHETIC',expectedBoot:1,fieldConfirmed:true});
 const drives=sent.filter(r=>r.text.includes(' DRIVE '));assert.ok(drives.length>=1);
 const first=drives[0].at;
 for(const r of drives){const ttl=Number(r.text.split(' ').at(-2));assert.ok(ttl>=50&&ttl<=200);assert.ok(r.at-first+ttl<=210,'Lease cannot extend a 200ms authorized window except bounded test scheduling jitter');}
 assert.equal(socket.readyState,3);assert.equal(pwm,0);assert.equal(armed,false);
 const meta=JSON.parse(fs.readFileSync(output+'.meta.json'));
 assert.equal(meta.timingClass,'SHORT_PULSE_NOT_STEADY');assert.equal(meta.stopAck,true);assert.equal(meta.finalZero,true);assert.equal(meta.pulseSafetyClaim,false);
 owner='NONE';const interruptStart=sent.length;
 await collect({ip:'192.168.1.2',wheel:'ALL',target:100,mode:'PWM',duration:1000,stopAfterMs:100,secrets,output:path.join(dir,'interrupt.jsonl'),execute:true,expectedFirmware:'SYNTHETIC',expectedBoot:1,fieldConfirmed:true});
 const interrupt=sent.slice(interruptStart),lastDrive=interrupt.findLast(r=>r.text.includes(' DRIVE ')),interruptStop=interrupt.findLast(r=>r.text.endsWith(' STOP'));
 assert.ok(interruptStop.at-lastDrive.at<Number(lastDrive.text.split(' ').at(-2)),'STOP interrupts a still-live lease');
 assert.equal(JSON.parse(fs.readFileSync(path.join(dir,'interrupt.jsonl.meta.json'))).timingClass,'SHORT_PULSE_NOT_STEADY');
 owner='NONE';const longStart=sent.length;
 await collect({ip:'192.168.1.2',wheel:'ALL',target:100,mode:'PWM',duration:1200,secrets,output:path.join(dir,'long.jsonl'),execute:true,expectedFirmware:'SYNTHETIC',expectedBoot:1,fieldConfirmed:true});
 const long=sent.slice(longStart),longDrives=long.filter(r=>r.text.includes(' DRIVE '));
 assert.ok(longDrives.length>=8);
 assert.ok(longDrives.every(r=>Number(r.text.split(' ').at(-2))===200),'Long trials never issue a latency-sensitive short tail lease');
 assert.ok(long.findLast(r=>r.text.endsWith(' STOP')).at-longDrives[0].at<1200);
 const longMeta=JSON.parse(fs.readFileSync(path.join(dir,'long.jsonl.meta.json')));
 assert.equal(longMeta.stopAck,true);assert.equal(longMeta.finalZero,true);
 assert.ok(longMeta.effectiveDriveMs>=1000&&longMeta.effectiveDriveMs<1200);
 await assert.rejects(collect({ip:'192.168.1.2',mode:'PWM',target:100,duration:200,secrets,output,execute:true}),/field confirmation/);
 owner='BLE';const before=sent.length;
 await assert.rejects(collect({ip:'192.168.1.2',mode:'PWM',target:100,duration:200,secrets,output:path.join(dir,'foreign.jsonl'),execute:false}),/Another Owner/);
 assert.equal(sent.slice(before).filter(r=>/ (HELLO|STOP|ARM|DRIVE)($| )/.test(r.text)).length,0,'Preflight refusal must not STOP a foreign Owner');
 const noIo=sent.length;
 await assert.rejects(collect({ip:'192.168.1.2',mode:'PWM',target:100,duration:200,secrets,output,execute:false}),/Evidence path/);
 await assert.rejects(observe({ip:'192.168.1.2',output,duration:500}),/Evidence path/);
 assert.equal(sent.length,noIo);assert.equal(JSON.parse(fs.readFileSync(output+'.meta.json')).stopAck,true);
 console.log('collector_short_window PASS: actual mocked 200ms execution / bounded leases / STOP ACK / zero / field gate; hardware NOT_RUN');
})().catch(e=>{console.error(e);process.exitCode=1});
