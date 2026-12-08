const assert=require('node:assert/strict'),fs=require('node:fs'),vm=require('node:vm');
const page=fs.readFileSync(require('node:path').join(__dirname,'../motor_bench/RemotePage.h'),'utf8');
const elements=new Map(),dirs=[...page.matchAll(/<button data-dir="([^"]+)"/g)].map(m=>m[1]);
assert.deepEqual(dirs,['fl','f','fr','l','r','bl','b','br']);
function element(id=''){const e={value:'40',dataset:{dir:id},children:[],textContent:'',append(...a){this.children.push(...a)},setPointerCapture(){},setAttribute(){}};Object.defineProperty(e,'id',{get(){return this._id},set(v){this._id=v;if(v)elements.set(v,this)}});e.id=id;return e}
const buttons=dirs.map(element),events={},intervals=new Map();let timer=0,socket,now=0;const storage=new Map();const localStorage={getItem:k=>storage.get(k)||null,setItem:(k,v)=>storage.set(k,v),removeItem:k=>storage.delete(k)};
const document={hidden:false,getElementById(id){if(!elements.has(id))element(id);return elements.get(id)},querySelectorAll(){return buttons},createElement(){return element()},addEventListener(k,v){events[k]=v}};
class WS{constructor(){this.readyState=1;this.bufferedAmount=0;this.sent=[];socket=this}send(s){this.sent.push(s)}close(){this.readyState=3;this.onclose()}}
const ctx={localStorage,fetch:async()=>({ok:true,text:async()=>'test-ticket'}),document,window:{addEventListener(k,v){events[k]=v}},location:{host:'192.168.1.99'},WebSocket:WS,performance:{now:()=>now},setInterval(f){intervals.set(++timer,f);return timer},clearInterval(t){intervals.delete(t)},setTimeout(f){ctx.reconnect=f},console};
vm.createContext(ctx);vm.runInContext(page.match(/<script>([\s\S]*?)<\/script>/)[1],ctx);
const $=id=>document.getElementById(id),tick=()=>{for(const f of [...intervals.values()])f()};
function status(armed,epoch=100,more={}){socket.onmessage({data:JSON.stringify({armed,epoch,seq:10000,at:1000,owner:'WIFI',ownerSession:vm.runInContext('sid',ctx),manualPwmCeiling:200,manualPwmMinimum:0,watchdogMs:250,fault:false,boot:1,encoderValid:15,counts:[0,-2,3,4],rawCps:[0,-20,30,40],pwm:[0,0,0,0],targetPwm:[0,0,0,0],speedHealthy:15,speedFault:['NONE','NONE','NONE','NONE'],...more})})}
async function check(){
 $('token').value='local-test-token';$('login').onclick();await new Promise(setImmediate);socket.onopen();assert.equal(socket.sent.pop(),'SESSION test-ticket');assert.equal(storage.get('mibot-console-identity'),'local-test-token');
 socket.onmessage({data:JSON.stringify({result:'SESSION',session:77,owner:'NONE',at:1000})});assert.match(socket.sent.pop(),/^W1 77 1 1 HELLO$/);
 status(false);buttons[1].onpointerdown({preventDefault(){},pointerId:1});assert.equal(socket.sent.length,0);
 $('arm').onclick();assert.match(socket.sent.pop(),/ ARM$/);
 const expected={fl:[20,40],f:[40,40],fr:[40,20],l:[-40,40],r:[40,-40],bl:[-20,-40],b:[-40,-40],br:[-40,-20]};
 let epoch=100;
 for(const b of buttons){status(true,++epoch);b.onpointerdown({preventDefault(){},pointerId:1});assert.ok(socket.sent.pop().endsWith(` DRIVE ${expected[b.id].join(' ')} 250 1250`));b.onpointerup();assert.match(socket.sent.pop(),/ DRIVE 0 0 250 1250$/);b.onpointerdown({preventDefault(){},pointerId:1});assert.ok(socket.sent.pop().includes(' DRIVE '),'Release retains ARM for the next direction');b.onpointerup();assert.match(socket.sent.pop(),/ DRIVE 0 0 250 1250$/)}
 assert.equal($('wheels').children.length,4);$('stop').onclick();assert.match(socket.sent.pop(),/ STOP$/);status(true,epoch);assert.ok(!$('link').textContent.includes('已 ARM'),'Late pre-STOP state cannot show ARM');
 for(const [i,w] of ['LF','LR','RF','RR'].entries()){
  $('pwm-'+w).value=String(40+i*10);$('pwm-'+w).oninput();assert.equal($('value-'+w).textContent,String(40+i*10));
  for(const [name,sign] of [['forward',1],['reverse',-1]]){
   status(true,++epoch);const b=$(w+'-'+name);b.onpointerdown({preventDefault(){},pointerId:2});assert.match(socket.sent.pop(),new RegExp(` WHEEL ${w} ${sign*(40+i*10)} 250 1250$`));tick();assert.equal(socket.sent.length,1,'Renewal must not wait for delayed ACK');socket.sent=[];status(true,epoch);tick();assert.equal(socket.sent.length,1);socket.sent=[];b.onpointerup();assert.match(socket.sent.pop(),/ DRIVE 0 0 250 1250$/);
  }
 }
 $('pwm-LF').value='999';status(true,++epoch);$('LF-forward').onpointerdown({preventDefault(){},pointerId:3});assert.match(socket.sent.pop(),/ WHEEL LF 120 250 1250$/);$('LF-stop').onclick();assert.match(socket.sent.pop(),/ STOP$/);
 assert.match($('read-LF').textContent,/AB累计 0/);assert.match($('read-LR').textContent,/AB累计 -2 · counts\/s -20/);assert.match($('read-RF').textContent,/RPM 未知/);
 status(false,++epoch,{encoderValid:15,speedHealthy:14,fault:true,speedFault:['NO_RESPONSE','NONE','NONE','NONE']});assert.match($('read-LF').textContent,/NO_RESPONSE/);assert.match($('read-LF').textContent,/AB累计 0 · counts\/s 未知\/失效/);assert.match($('read-LR').textContent,/counts\/s -20/);status(false,epoch,{encoderValid:1,speedHealthy:15});assert.match($('read-LR').textContent,/AB累计 未知/);status(false,epoch,{fault:true});assert.match($('summary').textContent,/fault 是/);
 now=1600;tick();assert.match($('read-LF').textContent,/AB累计 未知/);assert.match($('summary').textContent,/过期/);socket.sent=[];now=0;
 for(const event of ['blur','pagehide','pointercancel','visibilitychange']){
  status(true,++epoch);$('LF-forward').onpointerdown({preventDefault(){},pointerId:4});socket.sent=[];
  if(event==='pointercancel')$('LF-forward').onpointercancel();else {document.hidden=true;events[event]()}
  assert.match(socket.sent.pop(),/ STOP$/);
 }
 status(true,++epoch);$('RF-forward').onpointerdown({preventDefault(){},pointerId:5});socket.close();tick();assert.match($('read-RF').textContent,/未知/);assert.equal(intervals.size,1,'Disconnect clears renewal');ctx.reconnect();await new Promise(setImmediate);socket.onopen();assert.equal(socket.sent.pop(),'SESSION test-ticket');assert.ok(!socket.sent.some(s=>s.endsWith(' ARM')));
 socket.onmessage({data:JSON.stringify({result:"SESSION",session:78,at:1000})});status(true,++epoch);socket.bufferedAmount=4097;socket.sent=[];$('LF-forward').onpointerdown({preventDefault(){},pointerId:6});assert.match(socket.sent.pop(),/ STOP$/);assert.equal(socket.sent.length,0);socket.bufferedAmount=0;assert.ok(!page.includes('CLEARFAULT'));assert.ok(page.includes('7PPR'));assert.ok(page.includes('其余三轮归零'));
 socket.sent=[];socket.onmessage({data:JSON.stringify({result:'SESSION',session:79,epoch:20,owner:'BLE',ownerSession:999,at:1000})});assert.equal(socket.sent.length,0,'Background reconnect never takes a foreign owner');$('takeover').onclick();assert.match(socket.sent.pop(),/ TAKEOVER$/);assert.ok(!socket.sent.some(s=>s.endsWith(' ARM')));
 $('forget').onclick();assert.equal(storage.size,0);assert.equal($('token').value,'');storage.set('mibot-console-identity','local-test-token');socket.sent=[];vm.runInNewContext(page.match(/<script>([\s\S]*?)<\/script>/)[1],{...ctx});await new Promise(setImmediate);assert.equal($('token').value,'local-test-token');socket.onopen();assert.equal(socket.sent.pop(),'SESSION test-ticket');assert.ok(!socket.sent.some(s=>s.endsWith(' ARM')),'Remembered identity does not auto ARM');
 console.log('PASS: independent LF/LR/RF/RR PWM/direction, 120 experimental range, firmware cap metadata, forward differential mix, release retains ARM, remembered identity, forget, explicit STOP revokes, ACK-independent renewal, raw valid/stale telemetry, fault, hide/cancel/disconnect, no auto ARM');
}
check().catch(e=>{console.error(e);process.exitCode=1});
